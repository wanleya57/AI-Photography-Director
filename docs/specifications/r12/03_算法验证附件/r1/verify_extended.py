"""CPU-only tests of selected draft contracts; not Android integration or real photography."""
import numpy as np, json, csv, re, sqlite3, tempfile, pathlib, sys, platform
from scipy.special import ndtr
from numpy.polynomial.hermite import hermgauss
from scipy.integrate import quad
ROOT=pathlib.Path(__file__).resolve().parent
T=[]
def check(name,fn):
    try:T.append(dict(test=name,status='PASS',detail=fn()))
    except Exception as e:T.append(dict(test=name,status='FAIL',detail=repr(e)))
def update(mu,S,a,y,tau):
    v=S[a,a]+tau*tau
    if v<=1e-15:return mu.copy(),S.copy()
    c=S[:,a];return mu+c*(y-mu[a])/v,S-np.outer(c,c)/v
z,w=hermgauss(64);z*=np.sqrt(2);w/=np.sqrt(np.pi)
def exact(mu,b):
    cuts=sorted(set((mu[j]-mu[i])/(b[i]-b[j]) for i in range(len(mu)) for j in range(i) if abs(b[i]-b[j])>1e-14));cuts=[-np.inf]+[c for c in cuts if abs(c)<12]+[np.inf];v=0.
    for l,h in zip(cuts,cuts[1:]):
        mid=(l+h)/2 if np.isfinite(l) and np.isfinite(h) else h-1 if np.isfinite(h) else l+1 if np.isfinite(l) else 0
        k=np.argmax(mu+b*mid);v+=mu[k]*(ndtr(h)-ndtr(l))+b[k]*(np.exp(-l*l/2)-np.exp(-h*h/2))/np.sqrt(2*np.pi)
    return v
def kg():
    rng=np.random.default_rng(123);errs=[]; gh=[]
    for _ in range(200):
        A=rng.normal(size=(5,5))*.1;S=A@A.T;mu=rng.normal(.5,.2,5);a=int(rng.integers(5));tau=rng.uniform(.01,.5);s=np.sqrt(S[a,a]+tau*tau);b=S[:,a]/s
        m,P=update(mu,S,a,mu[a]+s,tau);assert np.allclose(m,mu+b) and np.linalg.eigvalsh(P).min()>-1e-10
        v=exact(mu,b);ref=quad(lambda t:max(mu+b*t)*np.exp(-t*t/2)/np.sqrt(2*np.pi),-12,12,epsabs=1e-9,limit=200)[0];assert v>=max(mu)-1e-10;errs.append(abs(v-ref));gh.append(abs(v-w@np.max(mu[None,:]+z[:,None]*b,axis=1)))
    assert max(errs)<1e-6
    return dict(cases=200,max_exact_quad_error=max(errs),max_GH64_error=max(gh))
def noise():
    assert max(0,.6-.7)==0 and abs((max(0,.5-.8)+max(0,.9-.8))/2-.05)<1e-12
    m,S=update(np.array([.8,.7]),np.zeros((2,2)),1,.9,.2);assert np.allclose(m,[.8,.7]) and exact(m,np.zeros(2))==.8
    return 'old truncation=0; noisy observation EI=.05; known latent KG=0'
def geometry():
    rng=np.random.default_rng(1);r=[];h=1.5
    for deg in [5,10,20,40]:
        a=np.deg2rad(deg);ray=np.array([np.cos(a),-np.sin(a),0]);C=np.array([0,h,0]);X=C-h/ray[1]*ray;assert abs(X[1])<1e-12
        d=h/np.tan(a);est=h/np.tan(a+rng.normal(0,np.deg2rad(.5),10000));r.append(dict(angle_deg=deg,distance_m=d,p90_abs_error_m=float(np.quantile(abs(est-d),.9)),linear_sd_m=h/np.sin(a)**2*np.deg2rad(.5)))
    D=np.diag([1,-1,-1,1]);assert np.allclose(D@D,np.eye(4)) and np.linalg.det(D[:3,:3])==1
    A=np.eye(4);A[:3,3]=[2,1,4];B=np.eye(4);B[:3,3]=[4,2,3];G=np.eye(4);G[:3,:3]=[[0,-1,0],[1,0,0],[0,0,1]];G[:3,3]=[1,2,3];assert np.allclose(np.linalg.inv(A)@B,np.linalg.inv(G@A)@(G@B))
    K=np.array([[1000,0,640],[0,1000,360],[0,0,1]]);H=np.array([[.5,0,-50],[0,.5,-20],[0,0,1]]);assert np.allclose(H@(K@np.array([.1,.2,1])),(H@K)@np.array([.1,.2,1]))
    return r
def clocks():
    rng=np.random.default_rng(9);e=[]
    for _ in range(1000):
        th=rng.uniform(-1000,1000);d1,d2,p=rng.uniform(0,100,3);t1=0;t2=d1+th;t3=t2+p;t4=d1+p+d2;est=((t2-t1)+(t3-t4))/2;delta=t4-t1-(t3-t2);assert abs(est-th-(d1-d2)/2)<1e-9 and abs(est-th)<=delta/2+1e-9;e.append(abs(est-th))
    assert json.loads(json.dumps({'ns':str(2**63-1)}))['ns']==str(2**63-1)
    return dict(cases=1000,max_error_ms=max(e),assumption='constant clock rate; synthetic')
def transaction():
    with tempfile.TemporaryDirectory() as d:
        p=pathlib.Path(d)/'db';c=sqlite3.connect(p);c.execute('create table tx(id text primary key,state text)');c.commit()
        def reserve(c,i):
            with c:cur=c.execute('insert or ignore into tx values (?,?)',(i,'SUBMIT_INTENT'))
            return cur.rowcount==1
        assert reserve(c,'capture1') and not reserve(c,'capture1');c.close();c=sqlite3.connect(p);c.execute("update tx set state='UNKNOWN_OUTCOME' where state='SUBMIT_INTENT'");c.commit();assert not reserve(c,'capture1') and reserve(c,'capture2');assert c.execute("select state from tx where id='capture1'").fetchone()[0]=='UNKNOWN_OUTCOME';c.close()
    return 'SQLite durable intent, duplicate, reopen, distinct ID; not hardware or concurrency test'
def sim():
    x=np.linspace(-1,1,11);n=len(x);S0=.04*np.exp(-(x[:,None]-x[None,:])**2/(2*.45**2));m0=np.full(n,.5);methods=['random','CGLS_proxy','cost_EI','DVAPS_proxy','direct_capture','DVAPS_fixed'];rows=[];rng=np.random.default_rng(20261127)
    for scene in ['matched_GP','step_occlusion','heteroscedastic','flat','drifting']:
      for trial in range(120):
        f=rng.multivariate_normal(m0,S0);noise=rng.normal(size=n);tau=np.full(n,.07)
        if scene=='step_occlusion':f=.45+.18*(x>.2)+.06*np.cos(4*x)+rng.normal(0,.025,n)
        if scene=='heteroscedastic':tau=np.where(x>0,.23,.04)
        if scene=='flat':f=np.full(n,.5)
        drift=rng.normal(0,.045,n) if scene=='drifting' else np.zeros(n)
        for method in methods:
          mu,S=update(m0,S0,5,f[5]+tau[5]*noise[5],tau[5]);seen={5};ys={5:f[5]+tau[5]*noise[5]};pos=5;remain=1.6;spent=0.;obs=0;rr=np.random.default_rng(trial+123)
          for step in range(0 if method=='direct_capture' else 4):
            dist=abs(x-x[pos]);J=np.where(dist<=remain+1e-9)[0];bestcap=max(mu[J]-.04*dist[J]);cand=[a for a in J if a not in seen]
            if not cand:break
            if method=='random':a=int(rr.choice(cand))
            elif method=='CGLS_proxy':a=max(cand,key=lambda j:max(ys[k]-.10*abs(x[k]-x[j]) for k in ys)-.04*dist[j])
            elif method=='cost_EI':
              sd=np.sqrt(np.maximum(np.diag(S),1e-15));diff=mu-max(mu[list(seen)]);zz=diff/sd;EI=diff*ndtr(zz)+sd*np.exp(-zz*zz/2)/np.sqrt(2*np.pi);a=max(cand,key=lambda j:EI[j]/(.03+.04*dist[j]))
            else:
              vals=[]
              for a0 in cand:
                J2=np.where(abs(x-x[a0])<=remain-dist[a0]+1e-9)[0];b=S[J2,a0]/np.sqrt(S[a0,a0]+tau[a0]**2);base=mu[J2]-.04*abs(x[J2]-x[a0]);vals.append(w@np.max(base[None,:]+z[:,None]*b,axis=1)-.03-.04*dist[a0])
              k=int(np.argmax(vals));a=int(cand[k]);
              if method=='DVAPS_proxy' and vals[k]<=bestcap+1e-9:break
            remain-=dist[a];spent+=dist[a];pos=a;obs+=1;seen.add(a);y=f[a]+step*drift[a]+tau[a]*noise[a];ys[a]=y;mu,S=update(mu,S,a,y,tau[a]);
          dist=abs(x-x[pos]);J=np.where(dist<=remain+1e-9)[0]
          j=int(max(J,key=lambda j:max(ys[k]-.10*abs(x[k]-x[j]) for k in ys)-.04*dist[j])) if method=='CGLS_proxy' else int(J[np.argmax(mu[J]-.04*dist[J])]);spent+=dist[j];q=f[j]+obs*drift[j];assert spent<=1.6+1e-8 and obs<=4
          rows.append(dict(scenario=scene,trial=trial,method=method,quality=float(q),move_m=float(spent),extra_observations=obs,net=float(q-.04*spent-.03*obs)))
    write('simulation_extended_raw.csv',list(rows[0]),[list(r.values()) for r in rows]);summary=[]
    for scene in sorted(set(r['scenario'] for r in rows)):
      for m in methods:
        a=[r for r in rows if r['scenario']==scene and r['method']==m];summary.append([scene,m,len(a)]+[round(float(np.mean([r[k] for r in a])),6) for k in ['quality','move_m','extra_observations','net']])
    write('simulation_extended_summary.csv',['scenario','method','n','quality','move_m','extra_observations','net'],summary);return dict(runs=len(rows),scenarios=5,trials=120,budget='1.6m, <=4 additional observations, 1 terminal capture; 1D proxy')
def write(name,head,rows):
    with (ROOT/name).open('w',newline='',encoding='utf-8-sig') as f:wri=csv.writer(f);wri.writerow(head);wri.writerows(rows)
def audit(src):
    rows=[];urls={};refs=[]
    for p in sorted(src.glob('*.md')):
      s=p.read_text()
      for i,l in enumerate(s.splitlines(),1):
        for u in re.findall(r'https?://[^\s<>\])]+',l):urls.setdefault(u,[]).append(f'{p.name[:2]}:{i}')
        for r in re.findall(r'【\d+†[^】]+】',l):refs.append([p.name,i,r])
      for m in re.finditer(r'^```([^\n]*)\n(.*?)^```[ \t]*$',s,re.M|re.S):
        lang,code=m.groups();lang=lang.strip();line=s[:m.start()].count('\n')+1;status='NOT_RUN';detail='illustrative or incomplete language context'
        try:
          if lang=='python':compile(code,str(p),'exec');status='SYNTAX_PASS';detail='not runtime'
          elif lang=='json':json.loads(code);status='PARSE_PASS';detail='not schema validation'
          elif lang=='protobuf':
            bad=[l.strip() for l in code.splitlines() if re.match(r'\s*(?:repeated\s+)?\w+\s+\w+\s*;',l)];status='STATIC_FAIL' if bad else 'NOT_RUN';detail='missing field numbers: '+'; '.join(bad) if bad else 'no protoc; incomplete dependencies'
          elif lang=='kotlin':detail='no Android SDK/standalone project'
        except Exception as e:status='FAIL';detail=str(e)
        rows.append([p.name,line,lang,status,detail])
    write('code_audit.csv',['file','line','language','status','detail'],rows);write('url_inventory.csv',['url','locations','status'],[(u,';'.join(v),'NOT_VERIFIED_INVENTORY') for u,v in sorted(urls.items())]);write('unresolved_citations.csv',['file','line','citation'],refs)
    return dict(files=len(list(src.glob('*.md'))),fences=len(rows),unique_urls=len(urls),unresolved_citation_occurrences=len(refs),code_status={s:sum(r[3]==s for r in rows) for s in set(r[3] for r in rows)})
if __name__=='__main__':
    for name,fn in [('posterior & KG',kg),('noise counterexample',noise),('geometry',geometry),('clocks',clocks),('transaction proxy',transaction),('simulation',sim)]:check(name,fn)
    if len(sys.argv)>1:check('inventory',lambda:audit(pathlib.Path(sys.argv[1])))
    (ROOT/'extended_results.json').write_text(json.dumps(dict(python=platform.python_version(),numpy=np.__version__,tests=T),ensure_ascii=False,indent=2));print(json.dumps(T,ensure_ascii=False,indent=2))
