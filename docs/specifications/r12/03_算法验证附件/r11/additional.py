import json, pathlib, numpy as np
from algorithms import *
from verify import fixture
from scipy.special import ndtr
from core_math import phi
P=pathlib.Path(__file__).parent
r=np.random.default_rng(471);errors=[]
for _ in range(100):
    A=r.normal(size=(2,2))*.15;S=A@A.T;mu=r.uniform(.3,.7,2);d=mu[1]-mu[0];sd=np.sqrt(S[0,0]+S[1,1]-2*S[0,1]);ref=d*ndtr(d/sd)+sd*phi(d/sd)
    err=abs(noisy_ei(mu,S,(0,),normals(2,10,123))[1]-ref);errors.append(err);assert err<.003
# CGLS deterministic ranking, hard veto and local constraint with all weights visible.
m,s,O=fixture(4,78);f=np.repeat(np.array([.2,.5,.8,.99])[:,None],5,axis=1);s=replace(s,features=f,stale=0);m=replace(m,w=np.zeros(5));assert cgls(m,s)==Action('OBSERVE',2)
a=m.allowed.copy();a[0,2]=False;mm=replace(m,allowed=a);assert cgls(mm,s)==Action('OBSERVE',1)
# Reserve test: an observation fits remaining B but leaves no time for final capture.
ss=replace(s,B=np.array([1,0,150,0,1]));assert np.all(m.obs[0]<=ss.B);assert best_terminal(m,ss)[0]==NONE
ss=replace(s,B=np.array([1,0,200,0,1]));assert best_terminal(m,ss)[0]==Action('CAPTURE',0) and not observe_options(m,ss)
assert cgls(replace(m,saved=.7),s,quality_target=.65)==SAVED
# No artifact and saved artifact do not call shutter.
class NoCall:
    def observe(self,*a):raise AssertionError('unexpected observation')
    def capture(self,*a):raise AssertionError('unexpected shutter')
mm=replace(m,allowed=np.zeros_like(m.allowed));assert run(mm,s,lambda m,s:best_terminal(m,s)[0],NoCall())['action']==NONE
mm=replace(mm,saved=.62);assert run(mm,s,lambda m,s:best_terminal(m,s)[0],NoCall())['action']==SAVED
# Independent accounting reconstruction from every trace.
import csv
rows=list(csv.DictReader((P/'trajectories.csv').open()));multi=0;fail=0;independent=0
for row in rows:
    m,s,_=fixture(5,18000+int(row['seed']),row['scene'],row['cost']);used=np.zeros(5,int);pos=s.pos;nobs=0
    for kind,j,ok,left in json.loads(row['trace']):
        assert m.allowed[pos,j];used+=m.move[pos,j]+(m.obs[j] if kind=='OBSERVE' else m.cap[j]);assert np.array_equal(s.B-used,left)
        if kind=='OBSERVE':nobs+=1;fail+=not ok
        pos=j
    assert np.array_equal(used,[int(row[k]) for k in ['observations','mm','ms','pose','cloud']]);multi+=nobs>=2;independent+=1
out={'deployed_NEI_1024_cases':100,'max_error':max(errors),'CGLS_rank_mask_reserve_no_shutter_cases':7,'ledger_recomputed':independent,'multi_observation_trajectories':multi,'failed_observations':fail}
print(json.dumps(out,indent=2));(P/'additional.json').write_text(json.dumps(out,indent=2))
