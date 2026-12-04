import numpy as np, csv, json, pathlib
from scipy.special import ndtr
from scipy.integrate import quad
from itertools import product
P=pathlib.Path(__file__).parent
def phi(x): return np.exp(-.5*x*x)/np.sqrt(2*np.pi)
def envelope(a,b):
    hull=[]
    for i in np.lexsort((a,b)):
        ai,bi=float(a[i]),float(b[i])
        if hull and bi==hull[-1][1]: hull.pop()
        while hull:
            aj,bj,lo=hull[-1]; x=(aj-ai)/(bi-bj)
            if x>lo: break
            hull.pop()
        hull.append((ai,bi,x if hull else -np.inf))
    v=0.
    for i,(ai,bi,lo) in enumerate(hull):
        hi=hull[i+1][2] if i+1<len(hull) else np.inf
        prob=ndtr(-lo)-ndtr(-hi) if lo>0 else ndtr(hi)-ndtr(lo)
        v+=ai*prob+bi*(phi(lo)-phi(hi))
    return v
def update(m,S,i,y,t):
    v=S[i,i]+t*t
    if v<=1e-15:return m.copy(),S.copy()
    c=S[:,i];return m+c*(y-m[i])/v,S-np.outer(c,c)/v
def math_test():
    rng=np.random.default_rng(44);err=[];jerr=[]
    for k in range(400):
        a=rng.normal(size=8);b=rng.normal(size=8);b[1]=b[0]
        if k%4==0:b*=1e-6
        v=envelope(a,b);cuts=sorted(set((a[j]-a[i])/(b[i]-b[j]) for i in range(len(a)) for j in range(i) if b[i]!=b[j] and abs((a[j]-a[i])/(b[i]-b[j]))<12));q=quad(lambda z:max(a+b*z)*phi(z),-12,12,points=cuts,epsabs=1e-9,limit=400)[0];err.append(abs(v-q));assert v>=max(a)-1e-10
        n=rng.normal(size=3);r=rng.normal(size=3);C=rng.normal(size=3);d=rng.normal()
        if abs(n@r)<.2:continue
        D=n@r;N=n@C+d;lam=-N/D;dl=np.r_[-n/D,N*n/D**2,-C/D+N*r/D**2,-1/D]
        J=np.outer(r,dl);J[:,:3]+=np.eye(3);J[:,3:6]+=lam*np.eye(3)
        p=np.r_[C,r,n,d];fun=lambda p:p[:3]-(p[6:9]@p[:3]+p[9])/(p[6:9]@p[3:6])*p[3:6]
        h=1e-6;FD=np.stack([(fun(p+h*e)-fun(p-h*e))/(2*h) for e in np.eye(10)],axis=1);jerr.append(np.max(np.abs(FD-J)/(1+np.abs(J))))
    print(max(err),max(jerr));assert max(err)<2e-6 and max(jerr)<1e-6
    return dict(envelope_cases=400,max_abs_quadrature_difference=max(err),ray_jacobian_cases=len(jerr),max_scaled_jacobian_difference=max(jerr))
def sim():
    x=np.linspace(-1,1,11);n=len(x);S0=.04*np.exp(-(x[:,None]-x[None,:])**2/(2*.45**2));m0=np.full(n,.5)
    rows=[];rng=np.random.default_rng(4444);scenes=['matched_GP','step','hetero','flat','drift'];methods=['direct','local_fixed','EI_fixed','KG_fixed','local_gate','EI_gate','KG_gate','KG_no_update'];costs=[(0.,0.),(.04,.03),(.08,.06)]
    for scene in scenes:
      for trial in range(60):
        f=rng.multivariate_normal(m0,S0);noise=rng.normal(size=(5,n));tau=np.full(n,.07)
        if scene=='step':f=.45+.18*(x>.2)+.06*np.cos(4*x)+rng.normal(0,.025,n)
        if scene=='hetero':tau=np.where(x>0,.23,.04)
        if scene=='flat':f=np.full(n,.5)
        drift=rng.normal(0,.045,n) if scene=='drift' else np.zeros(n)
        for cm,co in costs:
          for method in methods:
            y0=f[5]+tau[5]*noise[0,5];mu,S=update(m0,S0,5,y0,tau[5]);pos=5;remaining=1.6;spent=0.;seen={5};obs=0;ys={5:y0}
            for k in range(0 if method=='direct' else 4):
              dist=abs(x-x[pos]);J=np.flatnonzero(dist<=remaining+1e-9);base=max(mu[J]-cm*dist[J]);cand=[i for i in J if i not in seen]
              if not cand:break
              values={}
              for a in cand:
                J2=np.flatnonzero(abs(x-x[a])<=remaining-dist[a]+1e-9);b=S[J2,a]/np.sqrt(S[a,a]+tau[a]**2)
                if method=='KG_no_update':b=np.zeros_like(b)
                values[a]=envelope(mu[J2]-cm*abs(x[J2]-x[a]),b)-cm*dist[a]-co
              if method.startswith('local'):a=max(cand,key=lambda j:max(ys[i]-.1*abs(x[i]-x[j]) for i in ys)-cm*dist[j])
              elif method.startswith('EI'):
                sd=np.sqrt(np.maximum(np.diag(S),1e-15));dif=mu-max(mu[list(seen)]);z=dif/sd;ei=dif*ndtr(z)+sd*phi(z);a=max(cand,key=lambda j:ei[j]/max(co+cm*dist[j],1e-9))
              else:a=max(cand,key=values.get)
              if (method.endswith('gate') or method=='KG_no_update') and values[a]<=base+1e-9:break
              spent+=dist[a];remaining-=dist[a];pos=a;obs+=1;seen.add(a);y=f[a]+k*drift[a]+tau[a]*noise[k+1,a];ys[a]=y
              if method!='KG_no_update':mu,S=update(mu,S,a,y,tau[a])
            dist=abs(x-x[pos]);J=np.flatnonzero(dist<=remaining+1e-9);j=int(J[np.argmax(mu[J]-cm*dist[J])]);spent+=dist[j];q=f[j]+obs*drift[j];assert spent<=1.6+1e-8 and obs<=4
            rows.append([scene,trial,cm,co,method,float(q),float(spent),obs,float(q-cm*spent-co*obs)])
    with (P/'policy_raw.csv').open('w',newline='') as f:w=csv.writer(f);w.writerow(['scene','trial','cost_m','cost_obs','policy','quality','distance','observations','net']);w.writerows(rows)
    sums=[]
    for scene,(cm,co),m in product(scenes,costs,methods):
        a=np.array([r[5:] for r in rows if r[0]==scene and r[2:5]==[cm,co,m]]);sums.append([scene,cm,co,m,len(a),*a.mean(axis=0)])
    with (P/'policy_summary.csv').open('w',newline='') as f:w=csv.writer(f);w.writerow(['scene','cost_m','cost_obs','policy','n','quality','distance','observations','net']);w.writerows(sums)
    return dict(trajectories=len(rows),paired_trials=60,scenes=scenes,cost_pairs=3,policies=methods)
if __name__=='__main__':
    out={'math':math_test(),'sim':sim()};(P/'math_policy_results.json').write_text(json.dumps(out,indent=2));print(out)
