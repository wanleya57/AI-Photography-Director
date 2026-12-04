import numpy as np,json,csv,time,pathlib,itertools
from scipy.special import ndtr
from scipy.integrate import quad
from algorithms import *
from core_math import plan,phi
P=pathlib.Path(__file__).parent
rng=np.random.default_rng(91273)
def fixture(n=5,seed=0,scene='matched',cost='mid'):
    g=np.random.default_rng(seed);x=np.arange(n)*200;dist=abs(x[:,None]-x[None,:]);move=np.zeros((n,n,5),dtype=int);move[:,:,1]=dist;move[:,:,2]=dist*3;move[:,:,3]=(dist>400)
    obs=np.tile([1,0,150,0,1],(n,1));cap=np.tile([0,0,200,0,0],(n,1));allowed=np.ones((n,n),bool);local=dist<=400
    if scene=='blocked':allowed[0,-1]=False;allowed[1,-1]=False;allowed[-1,0]=False
    S=.035*np.exp(-dist**2/(2*350**2))+.008*np.eye(n);mu=.55+g.normal(0,.045,n);tau=np.linspace(.04,.12,n);rho=np.full(n,.88)
    if scene=='noisy':tau*=2;rho[2]=.4
    w=np.array([.008,.00002,.000003,.012,.003])*(0 if cost=='zero' else 1)
    m=Model(move,obs,cap,allowed,tau,rho,w,local,np.ones(5)/5);truth=g.multivariate_normal(mu,S)
    if scene=='jump':truth[-1]+=.30;truth[0]-=.12
    if scene=='flat':truth[:]=.55
    features=np.repeat(mu[:,None],5,axis=1)+g.normal(0,.04,(n,5));last=np.full(n,np.nan);y=truth[0]+tau[0]*g.normal();last[0]=y
    mu1,S1=posterior(mu,S,tau,0,y);features[0]=y
    s=State(0,np.array([3,1200,4300,2,3]),mu1,S1,features,(0,),last,0,y);noises=g.normal(size=(n,3));success=g.random((n,3))<rho[:,None]
    class Oracle:
        def __init__(self):self.captures=0;self.observations=0;self.f=features.copy()
        def observe(self,j,attempt):
            self.observations+=1
            if not success[j,attempt]:return None,None
            y=truth[j]+tau[j]*noises[j,attempt];self.f[j]=y;return y,self.f.copy()
        def capture(self,j):self.captures+=1;return float(truth[j])
    return m,s,Oracle

def tests():
    out={};z=normals(2,15,22);err=[]
    for _ in range(80):
        M=rng.normal(size=(2,2));S=M@M.T*.05;mu=rng.normal(size=2)*.2;d=mu[1]-mu[0];sig=np.sqrt(S[0,0]+S[1,1]-2*S[0,1]);expected=d*ndtr(d/sig)+sig*phi(d/sig)
        acq=noisy_ei(mu,S,(0,),z);err.append(abs(acq[1]-expected));assert acq[0]==0 and err[-1]<.001
    assert noisy_ei(np.array([.5,.5]),np.ones((2,2))*.04,(0,),z)[1]<1e-12
    assert np.allclose(noisy_ei(np.array([.5,.7]),np.zeros((2,2)),(0,),z),[0,.2])
    z3=normals(3,16,42)
    for _ in range(20):
        mu=rng.normal(size=3)*.2;sd=rng.uniform(.05,.3,3);S=np.diag(sd**2)
        expected=quad(lambda t:ndtr((t-mu[0])/sd[0])*ndtr((t-mu[1])/sd[1])*ndtr((mu[2]-t)/sd[2]),-5,5,epsabs=1e-11)[0]
        err.append(abs(noisy_ei(mu,S,(0,1),z3)[2]-expected));assert err[-1]<.001
    out['noisy_EI']={'pair_cases':80,'multi_incumbent_cases':20,'degenerate_cases':2,'max_error':max(err)}
    maxerr=0.
    for k in range(100):
        m,s,_=fixture(4,k,('blocked' if k%2 else 'matched'),('mid' if k%3 else 'zero'))
        a,v,values=lookahead(m,s,1,9,0);a0,v0,values0=plan(s.mu,s.S,m.tau,m.move,m.obs,m.cap,s.B,s.pos,m.w,m.allowed,m.success,m.saved,0.)
        assert (a.kind,a.j)==a0 and abs(v-v0)<1e-10 and values.keys()==values0.keys()
        maxerr=max(maxerr,abs(v-v0),*[abs(values[j]-values0[j]) for j in values])
    out['one_step_regression']={'cases':100,'max_error':maxerr};dif=[];agreement=0
    for k in range(8):
        m,s,_=fixture(3,100+k);s=replace(s,B=np.array([2,800,2500,2,2]));a,v,vals=lookahead(m,s,2,33,0);independent={}
        for j,r,t in observe_options(m,s):
            b=slope(s.S,m.tau,j);C=s.S-np.outer(b,b)
            def fun(z):return lookahead(m,replace(t,mu=s.mu+b*z,S=C),1,9,0)[1]*phi(z)
            ref=m.success[j]*quad(fun,-9,9,epsabs=2e-7,limit=160)[0]+(1-m.success[j])*lookahead(m,t,1,9,0)[1]-m.w@r
            independent[j]=ref;dif.append(abs(ref-vals[j]))
        base,bv=best_terminal(m,s);j=max(independent,key=independent.get);expected=Action('OBSERVE',j) if independent[j]>bv else base;agreement+=a==expected
    assert max(dif)<.003
    out['two_step_quadrature']={'states':8,'actions':len(dif),'max_error_order33':max(dif),'decision_agreement':int(agreement),'tolerance':.003}
    m,s,O=fixture(4,41);f=np.full_like(s.features,np.nan);last=np.full_like(s.last,np.nan)
    assert cgls(m,replace(s,features=f,last=last))==NONE
    assert cgls(m,replace(s,stale=2)).kind=='CAPTURE'
    for dim in range(5):
        o=m.obs.copy();o[:,dim]=s.B[dim]+1;mm=replace(m,obs=o);assert not observe_options(mm,s)
    mm=replace(m,allowed=np.zeros_like(m.allowed));assert best_terminal(mm,s)[0]==NONE and not observe_options(mm,s)
    mm=replace(mm,saved=.25);assert best_terminal(mm,s)[0]==SAVED
    j,r,t=observe_options(m,s)[0];f=receipt(m,s,j,None,None);assert np.array_equal(f.B,s.B-r) and np.array_equal(f.mu,s.mu) and f.observed==s.observed and f.stale==s.stale
    f=receipt(m,s,j,s.best-.1,s.features);assert f.stale==s.stale+1
    f=receipt(m,s,j,s.best+.1,s.features);assert f.stale==0
    class Failed:
        def observe(self,j,attempt):return None,None
        def capture(self,j):return .5
    forced=lambda m,s:Action('OBSERVE',observe_options(m,s)[0][0]) if observe_options(m,s) else best_terminal(m,s)[0]
    r=run(m,s,forced,Failed());assert r['used'][0]==s.B[0] and len(r['trace'])==s.B[0]+1
    try:run(m,s,lambda m,s:Action('OBSERVE',99),Failed());raise AssertionError('illegal accepted')
    except ValueError:pass
    out['constructed_cases']=14;return out

def benchmark():
    names=['direct','CGLS','CGLS_shared_terminal','NEI','DVAPS1','DVAPS2'];rows=[]
    for scene,cost,k in itertools.product(['matched','blocked','noisy','jump','flat'],['zero','mid'],range(12)):
        m,s,O=fixture(5,18000+k,scene,cost);z=normals(5,10,123)
        ps=[lambda m,s:best_terminal(m,s)[0],cgls,lambda m,s:cgls(m,s,shared_terminal=True),lambda m,s:ei(m,s,z),lambda m,s:dvaps(m,s,1),dvaps]
        for name,policy in zip(names,ps):
            oracle=O();t=time.perf_counter();r=run(m,s,policy,oracle);elapsed=time.perf_counter()-t
            assert oracle.captures==1 and oracle.observations==r['used'][0] and np.all(r['used']<=s.B) and np.all(r['used']>=0)
            assert sum(a[0]=='CAPTURE' for a in r['trace'])==1
            before=s.B
            for kind,j,ok,left in r['trace']:
                assert np.all(np.asarray(left)<=before) and np.all(np.asarray(left)>=0);before=np.asarray(left)
            rows.append(dict(scene=scene,cost=cost,seed=k,policy=name,quality=r['quality'],net=r['net'],observations=int(r['used'][0]),mm=int(r['used'][1]),ms=int(r['used'][2]),pose=int(r['used'][3]),cloud=int(r['used'][4]),seconds=elapsed,trace=json.dumps(r['trace'])))
    with (P/'trajectories.csv').open('w') as f:w=csv.DictWriter(f,fieldnames=rows[0]);w.writeheader();w.writerows(rows)
    summary=[]
    for cost,name in itertools.product(['zero','mid'],names):
        sub=[r for r in rows if r['cost']==cost and r['policy']==name];direct=[r for r in rows if r['cost']==cost and r['policy']=='direct'];delta=np.array([a['net']-b['net'] for a,b in zip(sub,direct)])
        summary.append(dict(cost=cost,policy=name,n=len(sub),quality=float(np.mean([r['quality'] for r in sub])),net=float(np.mean([r['net'] for r in sub])),observations=float(np.mean([r['observations'] for r in sub])),paired_delta=float(delta.mean()),median_runtime_s=float(np.median([r['seconds'] for r in sub]))))
    with (P/'summary.csv').open('w') as f:w=csv.DictWriter(f,fieldnames=summary[0]);w.writeheader();w.writerows(summary)
    return {'trajectories':len(rows),'all_budget_and_terminal_assertions_pass':True,'summary':summary}
if __name__=='__main__':
    a=tests();print(json.dumps(a,indent=2),flush=True);(P/'tests.json').write_text(json.dumps(a,indent=2));b=benchmark();(P/'benchmark.json').write_text(json.dumps(b,indent=2));print(json.dumps(b,indent=2),flush=True)
