"""Finite static-scene reference policies; no image scorer, motion controller or hardware.
All policies receive only approved geometry, current evidence and observation receipts.
"""
from dataclasses import dataclass, replace
import numpy as np
from numpy.polynomial.hermite import hermgauss
from core_math import belief, integer_resource, envelope, slope, posterior
from scipy.special import ndtri
from scipy.stats import qmc

@dataclass(frozen=True)
class Model:
    move: np.ndarray; obs: np.ndarray; cap: np.ndarray; allowed: np.ndarray
    tau: np.ndarray; success: np.ndarray; w: np.ndarray; local: np.ndarray
    feature_weights: np.ndarray; saved: float|None=None
    def validate(self):
        n=len(self.tau)
        for v,shape in [(self.move,(n,n,5)),(self.obs,(n,5)),(self.cap,(n,5))]: integer_resource(v,shape)
        if np.any(self.obs[:,0]<1) or np.any(self.cap[:,0]!=0) or np.any(self.move[:,:,0]!=0): raise ValueError('observation count')
        for v,shape in [(self.allowed,(n,n)),(self.local,(n,n))]:
            if v.shape!=shape or v.dtype.kind!='b':raise ValueError('mask')
        for v,shape in [(self.tau,(n,)),(self.success,(n,)),(self.w,(5,)),(self.feature_weights,(5,))]:
            if v.shape!=shape or not np.all(np.isfinite(v)) or np.any(v<0):raise ValueError('model values')
        if np.any(self.success>1) or not np.isclose(self.feature_weights.sum(),1) or (self.saved is not None and not np.isfinite(self.saved)):raise ValueError('model values')

@dataclass(frozen=True)
class State:
    pos: int; B: np.ndarray; mu: np.ndarray; S: np.ndarray
    # Five locally available composition/visibility/background/light/pose estimates.
    # NaN = unknown; CGLS excludes unknown candidates.
    features: np.ndarray; observed: tuple; last: np.ndarray
    stale: int=0; best: float=-np.inf

@dataclass(frozen=True)
class Action:
    kind: str; j: int=-1

NONE=Action('NO_ARTIFACT'); SAVED=Action('SAVED')

def terminal(m,s,mu=None):
    mu=s.mu if mu is None else mu
    acts=[]; vals=[]
    if m.saved is not None:acts.append(SAVED);vals.append(m.saved)
    for j in range(len(mu)):
        r=m.move[s.pos,j]+m.cap[j]
        if m.allowed[s.pos,j] and np.all(r<=s.B) and np.isfinite(mu[j]):acts.append(Action('CAPTURE',j));vals.append(mu[j]-m.w@r)
    return acts,np.array(vals)

def best_terminal(m,s,mu=None):
    acts,vals=terminal(m,s,mu)
    if not acts:return NONE,-np.inf
    i=int(np.argmax(vals));return acts[i],float(vals[i])

def observe_options(m,s):
    if best_terminal(m,s)[0]==NONE:return []
    result=[]
    for j in range(len(s.mu)):
        r=m.move[s.pos,j]+m.obs[j]
        if m.allowed[s.pos,j] and np.all(r<=s.B):
            nxt=replace(s,pos=j,B=s.B-r)
            if best_terminal(m,nxt)[0]!=NONE:result.append((j,r,nxt))
    return result

def receipt(m,s,j,y,features,jnd=.02,update=True):
    # Failure still reaches j; observation is None. Actual unknown arrival is outside this model.
    opts={a:(r,t) for a,r,t in observe_options(m,s)}
    if j not in opts:raise ValueError('unapproved observation')
    r,t=opts[j]
    if y is None:return t
    if not np.isfinite(y):raise ValueError('nonfinite receipt')
    f=np.asarray(features,float)
    if f.shape!=s.features.shape or np.any(np.isinf(f)):raise ValueError('features')
    mu,S=posterior(s.mu,s.S,m.tau,j,y) if update else (s.mu,s.S)
    last=s.last.copy();last[j]=y
    return replace(t,mu=mu,S=S,features=f.copy(),last=last,observed=tuple(sorted(set(s.observed+(j,)))),stale=0 if y>s.best+jnd else s.stale+1,best=max(s.best,y))

def cgls(m,s,jnd=.02,patience=2,shared_terminal=False,quality_target=None):
    # A user-confirmed threshold applies to a saved artifact, not a noisy observation.
    if quality_target is not None and m.saved is not None and m.saved>=quality_target:return SAVED
    rule=s.features@m.feature_weights
    estimates=np.where(np.isfinite(s.last),s.last,rule)
    base,_=best_terminal(m,s,None if shared_terminal else estimates)
    if base==NONE or s.stale>=patience:return base
    opts=[]
    for j,r,t in observe_options(m,s):
        if m.local[s.pos,j] and j!=s.pos and np.isfinite(rule[j]) and best_terminal(m,t,None if shared_terminal else estimates)[0]!=NONE:
            opts.append((float(rule[j]-m.w@r),j))
    return Action('OBSERVE',max(opts,key=lambda x:(x[0],-x[1]))[1]) if opts else base

def joint_samples(mu,S,z):
    e,U=np.linalg.eigh((S+S.T)/2)
    if e.min() < -1e-10:raise ValueError('non PSD')
    return mu+z@(U*np.sqrt(np.maximum(e,0))).T

def noisy_ei(mu,S,observed,z,xi=0.):
    if not observed:raise ValueError('no incumbent')
    f=joint_samples(mu,S,z)
    return np.maximum(f-f[:,list(observed)].max(axis=1)[:,None]-xi,0).mean(axis=0)

def normals(n,power=10,seed=734):
    return ndtri(np.clip(qmc.Sobol(n,scramble=True,seed=seed).random_base2(power),1e-15,1-1e-15))

def ei(m,s,z,margin=.001):
    base,_=best_terminal(m,s)
    if base==NONE or not s.observed:return base
    acq=noisy_ei(s.mu,s.S,s.observed,z)
    scores=[(m.success[j]*acq[j]-m.w@r,j) for j,r,t in observe_options(m,s) if j not in s.observed and m.success[j]>0]
    if not scores:return base
    val,j=max(scores,key=lambda x:(x[0],-x[1]));return Action('OBSERVE',j) if val>margin else base

def one_values(m,s):
    base,v=best_terminal(m,s); scores={}
    if base==NONE:return base,v,scores
    for j,r,t in observe_options(m,s):
        acts,a=terminal(m,t);b=slope(s.S,m.tau,j);bb=np.array([0 if x==SAVED else b[x.j] for x in acts]);rho=m.success[j]
        scores[j]=float(rho*envelope(a,bb)+(1-rho)*max(a)-m.w@r)
    return base,v,scores

def gh(order):
    x,w=hermgauss(order);return np.sqrt(2)*x,w/np.sqrt(np.pi)

def lookahead(m,s,h=2,order=9,margin=.001):
    """Receding horizon, exact leaf for one step; GH at earlier nodes.
    At hypothetical nodes maximize gross model value, not margin-adjusted policy.
    No global optimum claim for approximate h>1.
    """
    if h<=0:
        a,v=best_terminal(m,s);return a,v,{}
    base,v,one=one_values(m,s)
    if base==NONE:return base,v,{}
    scores=one
    if h>1 and s.B[0]>1:
        xs,ws=gh(order);scores={}
        for j,r,t in observe_options(m,s):
            rho=m.success[j];b=slope(s.S,m.tau,j);cov=s.S-np.outer(b,b);cov=(cov+cov.T)/2
            fail=lookahead(m,t,h-1,order,0)[1] if rho<1 else 0.
            succ=0.
            if rho>0:
                for x,w in zip(xs,ws):succ+=w*lookahead(m,replace(t,mu=s.mu+b*x,S=cov),h-1,order,0)[1]
            scores[j]=float(rho*succ+(1-rho)*fail-m.w@r)
    if not scores:return base,v,scores
    val,j=max(((v,j) for j,v in scores.items()),key=lambda x:(x[0],-x[1]))
    return (Action('OBSERVE',j),val,scores) if val>v+margin+1e-10 else (base,v,scores)

def dvaps(m,s,h=2,margin=.001,check=True):
    a,v,scores=lookahead(m,s,h,9,margin)
    if h>1 and s.B[0]>1 and check:
        a2,v2,scores2=lookahead(m,s,h,17,margin)
        # Approximation disagreement: conservative one-step fallback. Not a rigorous error bound.
        if a!=a2 or abs(v-v2)>.002 or any(abs(scores[k]-scores2[k])>.002 for k in scores):return lookahead(m,s,1,9,margin)[0]
        return a2
    return a

def run(m,s,policy,oracle,jnd=.02,update=True):
    """One terminal only, observations charged even on failure, no lookahead to oracle.
    oracle.observe(j,attempt) returns (scalar or None, current evidence); oracle.capture(j) only on terminal.
    """
    m.validate();belief(s.mu,s.S,m.tau);integer_resource(s.B,(5,))
    if not 0<=s.pos<len(s.mu) or s.features.shape!=(len(s.mu),5) or s.last.shape!=s.mu.shape:raise ValueError('state')
    B0=s.B.copy(); trace=[]; attempts=np.zeros(len(s.mu),int)
    for _ in range(int(B0[0])+1):
        a=policy(m,s)
        if a.kind=='OBSERVE':
            if a.j not in dict((j,t) for j,r,t in observe_options(m,s)):raise ValueError('illegal action')
            y,f=oracle.observe(a.j,int(attempts[a.j]));attempts[a.j]+=1
            s=receipt(m,s,a.j,y,f,jnd,update);trace.append((a.kind,a.j,y is not None,s.B.tolist()));continue
        if a==NONE:
            return dict(action=a,quality=None,net=None,used=(B0-s.B),trace=trace)
        if a not in terminal(m,s)[0]:raise ValueError('illegal terminal')
        r=np.zeros(5,dtype=int) if a==SAVED else m.move[s.pos,a.j]+m.cap[a.j]
        q=m.saved if a==SAVED else oracle.capture(a.j); used=B0-s.B+r
        trace.append((a.kind,a.j,True,(B0-used).tolist()))
        return dict(action=a,quality=q,net=q-m.w@used,used=used,trace=trace)
    raise AssertionError('observation count failed to terminate')
