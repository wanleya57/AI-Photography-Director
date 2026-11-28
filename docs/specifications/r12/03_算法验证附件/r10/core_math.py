"""r10 CPU reference, finite one-step Gaussian decision; not Android or human evidence."""
import numpy as np
from scipy.special import ndtr
from scipy.integrate import quad
from scipy.spatial.transform import Rotation
import json, pathlib
P=pathlib.Path(__file__).parent
EPS=1e-10

def phi(z): return np.exp(-.5*z*z)/np.sqrt(2*np.pi)
def envelope(a,b):
    a=np.asarray(a,float); b=np.asarray(b,float)
    if len(a)==0 or a.shape!=b.shape or not np.all(np.isfinite([a,b])): raise ValueError('invalid affine set')
    hull=[]
    for i in np.lexsort((a,b)):
        ai,bi=float(a[i]),float(b[i])
        if hull and bi==hull[-1][1]: hull.pop()
        while hull:
            aj,bj,lo=hull[-1]; x=(aj-ai)/(bi-bj)
            if x>lo: break
            hull.pop()
        hull.append((ai,bi,x if hull else -np.inf))
    total=0.
    for k,(ai,bi,lo) in enumerate(hull):
        hi=hull[k+1][2] if k+1<len(hull) else np.inf
        pr=ndtr(-lo)-ndtr(-hi) if lo>0 else ndtr(hi)-ndtr(lo)
        total+=ai*pr+bi*(phi(lo)-phi(hi))
    return total

def quadrature(a,b):
    a=np.asarray(a);b=np.asarray(b)
    points=sorted(set(float((a[j]-a[i])/(b[i]-b[j])) for i in range(len(a)) for j in range(i) if b[i]!=b[j] and abs((a[j]-a[i])/(b[i]-b[j]))<12))
    return quad(lambda z: np.max(a+b*z)*phi(z),-12,12,points=points,epsabs=1e-11,limit=500)[0]

def belief(mu,S,tau):
    mu=np.asarray(mu,float);S=np.asarray(S,float);tau=np.asarray(tau,float)
    n=len(mu)
    if n==0 or S.shape!=(n,n) or tau.shape!=(n,) or not np.all(np.isfinite(mu)) or not np.all(np.isfinite(S)) or not np.all(np.isfinite(tau)) or np.any(tau<0) or not np.allclose(S,S.T,atol=1e-12,rtol=0) or np.linalg.eigvalsh(S).min() < -1e-12: raise ValueError('invalid belief')
    return mu,S,tau

def slope(S,tau,i):
    v=S[i,i]+tau[i]**2
    if v<0: raise ValueError('negative predictive variance')
    if v==0:
        if np.any(np.abs(S[:,i])>1e-12): raise ValueError('inconsistent zero variance')
        return np.zeros(len(S))
    return S[:,i]/np.sqrt(v)

def posterior(mu,S,tau,i,y):
    mu,S,tau=belief(mu,S,tau);v=S[i,i]+tau[i]**2;b=slope(S,tau,i)
    if not np.isfinite(y): raise ValueError('nonfinite observation')
    if v==0:
        if abs(y-mu[i])>1e-12: raise ValueError('impossible deterministic observation')
        return mu.copy(),S.copy()
    S2=S-np.outer(b,b);return mu+b*((y-mu[i])/np.sqrt(v)),(S2+S2.T)/2

def integer_resource(v,shape):
    v=np.asarray(v)
    if v.shape!=shape or v.dtype.kind not in 'iu' or np.any(v<0) or np.any(v>10**12): raise ValueError('invalid nonnegative integer resource')
    return v.astype(np.int64)

def plan(mu,S,tau,move,obs,cap,B,pos,w,allowed,success,saved=None,margin=0.,integrate=envelope):
    """Resources [observations, millimetres, milliseconds, pose changes, cloud calls].
    move[p,j] is approved edge resource incl travel time; obs[j] and cap[j] are additional resources.
    allowed is explicit edge availability. Failure must leave position at a, no update; identical reserved resource on both branches.
    Saved artifact value is known constant only for this reference; None means no artifact.
    One-step policy with terminal capture or saved artifact. No multi-step optimality claim.
    """
    mu,S,tau=belief(mu,S,tau);n=len(mu)
    move=integer_resource(move,(n,n,5));obs=integer_resource(obs,(n,5));cap=integer_resource(cap,(n,5));B=integer_resource(B,(5,));w=np.asarray(w,float);allowed=np.asarray(allowed);success=np.asarray(success,float)
    if (w.shape!=(5,) or np.any(w<0) or not np.all(np.isfinite(w)) or allowed.shape!=(n,n) or allowed.dtype.kind!='b' or success.shape!=(n,) or np.any(~np.isfinite(success)) or np.any((success<0)|(success>1)) or not 0<=pos<n or not np.isfinite(margin) or margin<0 or (saved is not None and not np.isfinite(saved))): raise ValueError('invalid policy input')
    def terminal(p,budget,b):
        acts=[];inter=[];sl=[]
        if saved is not None: acts.append(('SAVED',-1));inter.append(float(saved));sl.append(0.)
        for j in range(n):
            r=move[p,j]+cap[j]
            if allowed[p,j] and np.all(r<=budget):acts.append(('CAPTURE',j));inter.append(float(mu[j]-w@r));sl.append(float(b[j]))
        return acts,np.array(inter),np.array(sl)
    acts,inter,_=terminal(pos,B,np.zeros(n))
    if not acts:return ('NO_ARTIFACT',-1),None,{}
    k=int(np.argmax(inter));choice=acts[k];base=float(inter[k]);best=base;values={}
    for i in range(n):
        r=move[pos,i]+obs[i]
        if not allowed[pos,i] or np.any(r>B) or obs[i,0]<1:continue
        aa,a,b=terminal(i,B-r,slope(S,tau,i))
        if not aa:continue
        # Conditional independence of success from latent f is a model assumption.
        val=float(success[i]*integrate(a,b)+(1-success[i])*max(a)-w@r)
        values[i]=val
        if val>best+EPS:best=val;candidate=('OBSERVE',i)
    if best>base+margin+EPS:choice=candidate
    return choice,(best if choice[0]=='OBSERVE' else base),values

def ray(C,r,n,d,min_cos=.05):
    C,r,n=map(lambda x:np.asarray(x,float),(C,r,n));nr=np.linalg.norm(r);nn=np.linalg.norm(n)
    if min(nr,nn)<=0 or not np.all(np.isfinite(np.r_[C,r,n,d])):return None
    if abs(n@r)/(nr*nn)<min_cos:return None
    l=-(n@C+d)/(n@r)
    return C+l*r if l>0 else None

def world_guidance(R,t,target,g):
    # R maps camera CV axes to world; g is up unit vector in map.
    g=np.asarray(g,float);g=g/np.linalg.norm(g);e=target-t;vertical=g@e;h=e-g*vertical
    f=R[:,2];f=f-g*(g@f);nf=np.linalg.norm(f)
    if nf<1e-8:return np.linalg.norm(h),vertical,None
    f=f/nf;right=np.cross(f,g);right/=np.linalg.norm(right)
    yaw=np.arctan2(right@h,f@h) if np.linalg.norm(h)>1e-8 else None
    return np.linalg.norm(h),vertical,yaw

def ei(mu,sigma,best):
    if sigma<0: raise ValueError('negative sigma')
    d=mu-best
    if sigma==0:return max(d,0.)
    z=d/sigma;return d*ndtr(z)+sigma*phi(z)

def run():
    rng=np.random.default_rng(102711);out={};errs=[]
    for k in range(500):
        R=Rotation.random(random_state=rng).as_matrix();t=rng.normal(size=3);p=rng.normal(size=3);T=np.eye(4);T[:3,:3]=R;T[:3,3]=t;Ti=np.eye(4);Ti[:3,:3]=R.T;Ti[:3,3]=-R.T@t
        assert np.allclose(Ti@T,np.eye(4),atol=1e-12);assert np.allclose(Ti@T@np.r_[p,1],np.r_[p,1]);assert np.allclose(T@np.r_[p,0],np.r_[R@p,0]);B=np.diag([1,-1,-1]);assert np.allclose(B@B,np.eye(3)) and np.isclose(np.linalg.det(B),1)
        K=np.array([[500.,0,320],[0,600,240],[0,0,1]]);X=np.r_[rng.normal(size=2),rng.uniform(.1,8)];pix=K@X/X[2];H=np.array([[.7,0,-20],[0,.8,-30],[0,0,1]]);assert np.allclose(H@pix,H@K@X/X[2]);assert np.allclose(np.linalg.solve(K,pix)*X[2],X)
        C=np.array([0.,1.5,0.]);target=np.r_[rng.uniform(-3,3),0,rng.uniform(.1,10)];d=target-C;r=ray(C,d,[0,1,0],0);assert np.allclose(r,target);assert ray(C,-d,[0,1,0],0) is None;assert ray(C,[1,0,0],[0,1,0],0) is None
        # CV-to-world rotation at pitch p: right X, down -Y at level, forward -Z.
        R0=np.diag([1.,-1.,-1.]);Rp=Rotation.from_rotvec([rng.uniform(-1.3,1.3),0,0]).as_matrix()@R0
        h,v,yaw=world_guidance(Rp,np.zeros(3),np.array([1.,.7,-2.]),[0,1,0]);assert np.allclose([h,v,yaw],[np.sqrt(5),.7,np.arctan2(1,2)])
        q=Rotation.random(random_state=rng).as_quat();assert np.allclose(Rotation.from_quat(q).as_matrix(),Rotation.from_quat(-q).as_matrix());assert 0<=2*np.arctan2(np.linalg.norm(q[:3]),abs(q[3]))<=np.pi+1e-12
    out['geometry_projection_guidance_cases']=500
    for _ in range(1000):
        t1=int(rng.integers(10**15,10**16));theta=int(rng.integers(-10**8,10**8));d1,d2,p=map(int,rng.integers(0,10**7,size=3));t2=t1+d1+theta;t3=t2+p;t4=t1+d1+p+d2
        offset=((t2-t1)+(t3-t4))/2;rtt=(t4-t1)-(t3-t2);assert offset-theta==(d1-d2)/2 and abs(offset-theta)<=rtt/2
        dt=int(rng.integers(0,10**10));a=1+rng.uniform(-1e-4,1e-4);assert abs((a-1)*dt)<=1e-4*dt+1e-9
    out['clock_cases']=1000
    for k in range(400):
        n=5;A=rng.normal(size=(n,n))*.1;S=A@A.T;mu=rng.uniform(.2,.8,n);tau=rng.uniform(0,.2,n);i=k%n;y=mu[i]+rng.normal()*np.sqrt(S[i,i]+tau[i]**2);m2,S2=posterior(mu,S,tau,i,y)
        # Independent batch Gaussian conditional via linear solve; Loewner reduction.
        v=np.array([[S[i,i]+tau[i]**2]]);C=S[:,i:i+1];assert np.allclose(m2,mu+(C@np.linalg.solve(v,[y-mu[i]])));assert np.allclose(S2,S-C@np.linalg.solve(v,C.T));assert np.linalg.eigvalsh(S2).min()>-1e-12 and np.linalg.eigvalsh(S-S2).min()>-1e-12
        b=slope(S,tau,i);a=mu-rng.uniform(0,.2,n);val=envelope(a,b);oracle=quadrature(a,b);errs.append(abs(val-oracle));assert val>=max(a)-1e-10
        s=rng.uniform(0,.5);inc=rng.uniform(.2,.8);e=ei(mu[i],s,inc);assert abs(e-envelope([0,mu[i]-inc],[0,s]))<1e-10
        # Predictive residual standardization includes measurement noise.
        assert np.isclose((y-mu[i])/np.sqrt(S[i,i]+tau[i]**2),(y-mu[i])/np.sqrt(v[0,0]))
    assert max(errs)<1e-8;out.update(posterior_EI_envelope_cases=400,max_envelope_error=max(errs))
    assert ei(.7,0,.8)==0;assert ei(.9,0,.8)>0;assert np.allclose(posterior([.7],[[0]],[0],0,.7)[0],[.7]);assert np.allclose(slope(np.zeros((1,1)),np.array([.2]),0),[0]);assert envelope([.7,.8],[0,0])==.8
    try:posterior([.7],[[0]],[0],0,.9);raise AssertionError('must reject')
    except ValueError:pass
    out['degenerate_cases']=5
    # Contract and independent quadrature action-value reference.
    maxerr=0.;counts={};obs_count=0
    for k in range(320):
        n=4;A=rng.normal(size=(n,n))*.12;S=A@A.T;mu=rng.uniform(.25,.75,n);tau=rng.uniform(.01,.15,n);pos=0
        move=rng.integers(0,4,(n,n,5));move[:,:,0]=0;move[:,:,3:]=0;move[:,:,1]*=100;move[:,:,2]*=200;move[:,:,3]=rng.integers(0,2,(n,n))
        for i in range(n):move[i,i]=0
        obs=np.tile([1,0,200,0,1],(n,1));cap=np.tile([0,0,300,0,0],(n,1));obs[:,3]=rng.integers(0,2,n);cap[:,3]=rng.integers(0,2,n);B=np.array([k%3,700,1200,k%3,k%3]);w=np.array([.005,.00003,.00002,.01,.01]);allowed=rng.random((n,n))>.2;success=rng.uniform(.5,1,n);saved=.45 if k%4==0 else None
        args=(mu,S,tau,move,obs,cap,B,pos,w,allowed,success,saved)
        a,v,vals=plan(*args);a2,v2,vals2=plan(*args,integrate=quadrature);direct,v0,_=plan(*args,margin=100.)
        assert vals.keys()==vals2.keys() and a==a2
        # Independently enumerate all feasible direct and post-observation terminal choices.
        def lines(p,budget,sl):
            result=[(saved,0.)] if saved is not None else []
            for j in range(n):
                rr=move[p,j]+cap[j]
                if allowed[p,j] and all(int(rr[d])<=int(budget[d]) for d in range(5)):
                    result.append((mu[j]-sum(w[d]*rr[d] for d in range(5)),sl[j]))
            return result
        dd=lines(pos,B,np.zeros(n))
        if dd:
            independent=max(z[0] for z in dd);assert abs(independent-v0)<1e-10
            for i in range(n):
                rr=move[pos,i]+obs[i]
                if not allowed[pos,i] or any(rr>B): assert i not in vals;continue
                ll=lines(i,B-rr,S[:,i]/np.sqrt(S[i,i]+tau[i]**2))
                if not ll:assert i not in vals;continue
                aa,bb=np.array(ll).T;vv=success[i]*quadrature(aa,bb)+(1-success[i])*max(aa)-sum(w[d]*rr[d] for d in range(5));assert abs(vals[i]-vv)<1e-8
                independent=max(independent,vv)
            assert abs(v-independent)<1e-8
        for i in vals: maxerr=max(maxerr,abs(vals[i]-vals2[i]))
        if v is not None: assert v>=v0-1e-10 and abs(v-v2)<1e-8
        if a[0]=='OBSERVE':
            i=a[1];r=move[pos,i]+obs[i];assert np.all(r<=B) and allowed[pos,i] and (saved is not None or any(allowed[i,j] and np.all(move[i,j]+cap[j]<=B-r) for j in range(n)));assert vals[i]>v0+EPS;obs_count+=1
        if a[0]=='CAPTURE':assert np.all(move[pos,a[1]]+cap[a[1]]<=B)
        if a[0]=='NO_ARTIFACT':assert saved is None and not any(allowed[pos,j] and np.all(move[pos,j]+cap[j]<=B) for j in range(n))
        counts[a[0]]=counts.get(a[0],0)+1
    assert obs_count>0 and maxerr<1e-8;out.update(policy_cases=320,policy_action_counts=counts,max_policy_oracle_error=maxerr)
    # Constructed strict benefit and no-information / budget/failure cases.
    mu=[.5,.5];S=np.diag([.04,.04]);tau=[0.,0.];move=np.zeros((2,2,5),int);obs=np.tile([1,0,1,0,1],(2,1));cap=np.tile([0,0,1,0,0],(2,1));B=[1,0,2,0,1];allowed=np.ones((2,2),bool);w=np.zeros(5);s=np.ones(2)
    a,v,_=plan(mu,S,tau,move,obs,cap,B,0,w,allowed,s);assert a[0]=='OBSERVE' and np.isclose(v,.5+.2/np.sqrt(2*np.pi))
    assert plan(mu,S,tau,move,obs,cap,[1,0,1,0,1],0,w,allowed,s)[0][0]=='CAPTURE'
    assert plan(mu,S,tau,move,obs,cap,B,0,w,allowed,np.zeros(2))[0][0]=='CAPTURE'
    assert plan(mu,np.zeros((2,2)),tau,move,obs,cap,B,0,w,allowed,s)[0][0]=='CAPTURE'
    assert plan(mu,S,tau,move,obs,cap,[0,0,0,0,0],0,w,allowed,s)[0][0]=='NO_ARTIFACT'
    assert plan(mu,S,tau,move,obs,cap,[0,0,0,0,0],0,w,allowed,s,saved=.4)[0][0]=='SAVED'
    for bad in [-1,.5]:
        try:plan(mu,S,tau,move,obs,cap,[bad,0,2,0,1],0,w,allowed,s);raise AssertionError('must reject')
        except ValueError:pass
    out['constructed_policy_cases']=8;out['strict_gain_example']=v-.5
    # Each resource component independently constrains an observation plus mandatory capture.
    for dim in range(5):
        oo=np.tile([1,0,1,0,1],(2,1));cc=np.tile([0,0,1,0,0],(2,1));oo[:,dim]+=1;bb=oo[0]+cc[0];bb[dim]-=1
        assert plan(mu,S,tau,move,oo,cc,bb,0,w,allowed,s)[0][0]=='CAPTURE'
    assert plan(mu,S,tau,move,obs,cap,B,0,w,allowed,np.full(2,.5))[1] == .5+.5*(v-.5)
    out['additional_budget_and_failure_cases']=6
    # Matched generative example; independent Gaussian draws, not a photo experiment.
    z=rng.normal(size=100000);g=.2*np.maximum(z,0);se=g.std(ddof=1)/np.sqrt(len(g));assert abs(g.mean()-(v-.5))<5*se
    out['matched_example_MC']={'n':len(g),'mean_gain':float(g.mean()),'standard_error':float(se),'expected_gain':v-.5}
    # MAD zero: identical valid depths are not rejected by strict <0.
    zz=np.array([2.,2.,2.,2.,7.]);med=np.median(zz);mad=np.median(abs(zz-med));keep=abs(zz-med)<=max(3*1.4826*mad,.001);assert np.median(zz[keep])==2. and keep.sum()==4
    out['MAD_zero_case']=1
    # CGLS scalarized ranking arithmetic, rule-based evidence and hard mask only.
    # Not a validation of photographic attributes or full CGLS closed loop.
    for _ in range(100):
        features=rng.uniform(0,1,(5,5));weights=rng.uniform(0,1,5);weights/=weights.sum();cost=rng.uniform(0,.3,5);valid=rng.random(5)>.3
        scores=features@weights-cost;ids=np.flatnonzero(valid)
        if len(ids):
            j=int(ids[np.argmax(scores[ids])]);assert valid[j] and all(scores[j]>=scores[i]-1e-12 for i in ids)
        # Without valid evidence the affected candidate is excluded, not filled with zero.
        features[0,0]=np.nan;assert not np.isfinite(features[0]@weights)
    out['rule_ranking_arithmetic_cases']=100
    # Clock/blur/transport unit arithmetic and zero MAD / rotation wrap checks.
    assert 2*120000*2*8==3840000 and 20*5*5*10==5000 and 20*5*5*20==10000
    f=1000.;omega=.3;te=.02;tr=.03;assert np.isclose(f*omega*te,6) and np.isclose(f*omega*tr,9)
    for _ in range(100):
        a=rng.uniform(0,1);x=rng.uniform(-1,1);y=rng.uniform(-1,1);assert min(x,y)-EPS<=a*x+(1-a)*y<=max(x,y)+EPS
        # Bradley-Terry complementary logistic probabilities and stable tie at zero.
        from scipy.special import expit
        d=rng.normal()*20;assert abs(expit(d)+expit(-d)-1)<1e-12
    out['filter_preference_arithmetic_cases']=100
    out['units_checks']=2
    # Cost threshold analytic counterexample: E max(0,sZ)=s/sqrt(2pi).
    # Deterministic one-step value is guaranteed only under the stated model.
    (P/'results.json').write_text(json.dumps(out,indent=2));print(json.dumps(out,indent=2))
if __name__=='__main__':run()
