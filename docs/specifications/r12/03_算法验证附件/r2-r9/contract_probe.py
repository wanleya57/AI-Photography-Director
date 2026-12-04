"""Runnable CPU reference subset of document 11, not a complete wire schema or Android client."""
import json, pathlib, sqlite3, tempfile, concurrent.futures, hashlib, re, unittest
from typing import Literal
from pydantic import BaseModel, ConfigDict, field_validator, model_validator, StrictInt, StrictStr, StrictBool
P=pathlib.Path(__file__).parent
class Strict(BaseModel):
    model_config=ConfigDict(extra='forbid',strict=True,allow_inf_nan=False)
class TimePoint(Strict):
    ns:StrictStr
    domain:Literal['DEVICE_MONOTONIC','CAMERA_REALTIME','CAMERA_UNKNOWN','ARCORE_FRAME','SERVER_MONOTONIC','UTC_LOG']
    clock_id:StrictStr
    semantic:StrictStr|None=None
    @field_validator('ns')
    @classmethod
    def i64(cls,v):
        if not re.fullmatch(r'0|[1-9][0-9]{0,18}',v) or int(v)>2**63-1:raise ValueError('nonnegative int64 decimal string')
        return v
class CaptureCommand(Strict):
    capture_id:StrictStr;session_id:StrictStr;plan_id:StrictStr;plan_revision:StrictInt;step_id:StrictStr;device_id:StrictStr
    authority_epoch:StrictInt;membership_epoch:StrictInt;user_authorization_id:StrictStr;expected_camera_session_epoch:StrictStr
    deadline:TimePoint|None=None;action:Literal['PREPARE','COMMIT','CANCEL','RECONCILE'];retention_intent:Literal['KEEP_RAW_SKIP_RETOUCH','KEEP_RAW_AND_PROCESS','DELETE_EXPLICIT']
    @model_validator(mode='after')
    def values(self):
        if min(self.plan_revision,self.authority_epoch,self.membership_epoch)<0:raise ValueError('negative revision')
        if not all([self.capture_id,self.session_id,self.plan_id,self.step_id,self.device_id,self.user_authorization_id,self.expected_camera_session_epoch]):raise ValueError('empty ID')
        return self
class Budget(Strict):
    observations:StrictInt;total_distance_m:float;elapsed_s:float;subject_actions:StrictInt;cloud_calls:StrictInt
    @model_validator(mode='after')
    def nonneg(self):
        if min(self.observations,self.total_distance_m,self.elapsed_s,self.subject_actions,self.cloud_calls)<0:raise ValueError('negative budget')
        return self
class Ledger:
    # One logical local device actor; DB CAS tested across connections. Simulated hardware call is outside DB.
    def __init__(self,p):
        self.p=p
        with self.db() as c:c.executescript('CREATE TABLE IF NOT EXISTS tx(id TEXT PRIMARY KEY, state TEXT, digest TEXT);CREATE TABLE IF NOT EXISTS active(id TEXT PRIMARY KEY,state TEXT);')
    def db(self):return sqlite3.connect(self.p,timeout=10)
    def reserve(self,cmd,now,epoch):
        if cmd.action!='COMMIT' or cmd.authority_epoch!=epoch or cmd.deadline is None or cmd.deadline.domain!=now.domain or cmd.deadline.clock_id!=now.clock_id or int(now.ns)>=int(cmd.deadline.ns):return False
        with self.db() as c:
            cur=c.execute('INSERT OR IGNORE INTO tx VALUES (?,?,?)',(cmd.capture_id,'SUBMIT_INTENT',None));return cur.rowcount==1
    def cancel(self,i):
        with self.db() as c:
            c.execute('INSERT OR IGNORE INTO tx VALUES (?,?,?)',(i,'CANCELED_CONFIRMED',None));return c.execute('SELECT state FROM tx WHERE id=?',(i,)).fetchone()[0]
    def recover(self):
        with self.db() as c:c.execute("UPDATE tx SET state='UNKNOWN_OUTCOME' WHERE state='SUBMIT_INTENT'")
    def persist(self,i,content):
        h=hashlib.sha256(content).hexdigest()
        with self.db() as c:
            return c.execute("UPDATE tx SET state='PERSISTED', digest=? WHERE id=? AND state IN ('SUBMIT_INTENT','UNKNOWN_OUTCOME')",(h,i)).rowcount==1
    def state(self,i):
        with self.db() as c:return c.execute('SELECT state,digest FROM tx WHERE id=?',(i,)).fetchone()
    def observation(self,i,state):
        assert state in {'SUCCEEDED','FAILED','EXPIRED','REJECTED'}
        with self.db() as c:
            c.execute('INSERT OR IGNORE INTO active VALUES (?,?)',(i,state));return c.execute('SELECT state FROM active WHERE id=?',(i,)).fetchone()[0]
class Tests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.l=Ledger(pathlib.Path(self.tmp.name)/'db');self.now=TimePoint(ns='10',domain='DEVICE_MONOTONIC',clock_id='boot-a');self.cmd=CaptureCommand(capture_id='cap',session_id='s',plan_id='p',plan_revision=1,step_id='x',device_id='a',authority_epoch=2,membership_epoch=1,user_authorization_id='u',expected_camera_session_epoch='c',deadline=TimePoint(ns='20',domain='DEVICE_MONOTONIC',clock_id='boot-a'),action='COMMIT',retention_intent='KEEP_RAW_SKIP_RETOUCH')
    def tearDown(self):self.tmp.cleanup()
    def test_i64(self):
        self.assertEqual(TimePoint.model_validate_json(TimePoint(ns=str(2**63-1),domain='SERVER_MONOTONIC',clock_id='s').model_dump_json()).ns,str(2**63-1))
        for x in [1,'-1','01','1e3',str(2**63)]:
            with self.assertRaises(ValueError):TimePoint(ns=x,domain='SERVER_MONOTONIC',clock_id='s')
    def test_enum(self):
        with self.assertRaises(ValueError):CaptureCommand.model_validate({**self.cmd.model_dump(),'action':'NEW'})
    def test_negative_budget(self):
        with self.assertRaises(ValueError):Budget(observations=-1,total_distance_m=0.,elapsed_s=0.,subject_actions=0,cloud_calls=0)
    def test_nan(self):
        with self.assertRaises(ValueError):Budget(observations=1,total_distance_m=float('nan'),elapsed_s=0.,subject_actions=0,cloud_calls=0)
    def test_duplicate_concurrent(self):
        with concurrent.futures.ThreadPoolExecutor(8) as e:r=list(e.map(lambda _:self.l.reserve(self.cmd,self.now,2),range(40)))
        self.assertEqual(sum(r),1)
    def test_cancel_before(self):
        self.assertEqual(self.l.cancel('cap'),'CANCELED_CONFIRMED');self.assertFalse(self.l.reserve(self.cmd,self.now,2))
    def test_cancel_after(self):
        self.assertTrue(self.l.reserve(self.cmd,self.now,2));self.assertEqual(self.l.cancel('cap'),'SUBMIT_INTENT')
    def test_expired(self):self.assertFalse(self.l.reserve(self.cmd,self.now.model_copy(update={'ns':'20'}),2))
    def test_clock(self):self.assertFalse(self.l.reserve(self.cmd,self.now.model_copy(update={'clock_id':'boot-b'}),2))
    def test_fencing(self):self.assertFalse(self.l.reserve(self.cmd,self.now,3))
    def test_crash_late(self):
        self.assertTrue(self.l.reserve(self.cmd,self.now,2));self.l.recover();self.assertEqual(self.l.state('cap')[0],'UNKNOWN_OUTCOME');self.assertFalse(self.l.reserve(self.cmd,self.now,2));self.assertTrue(self.l.persist('cap',b'mock photo'));self.assertFalse(self.l.persist('cap',b'new'));self.assertEqual(self.l.state('cap')[1],hashlib.sha256(b'mock photo').hexdigest())
    def test_active_terminal(self):
        self.assertEqual(self.l.observation('obs','EXPIRED'),'EXPIRED');self.assertEqual(self.l.observation('obs','SUCCEEDED'),'EXPIRED')
    def test_cancel_reserve_race(self):
        for i in range(30):
            cmd=self.cmd.model_copy(update={'capture_id':str(i)})
            with concurrent.futures.ThreadPoolExecutor(2) as e:
                a=e.submit(self.l.reserve,cmd,self.now,2);b=e.submit(self.l.cancel,str(i));ok=a.result();b.result()
            self.assertEqual(self.l.state(str(i))[0],'SUBMIT_INTENT' if ok else 'CANCELED_CONFIRMED')
    def test_mock_flow(self):
        # Mock 01->03->04->09->01 sequence, not camera/vision implementation.
        self.assertEqual(self.l.observation('analysis','SUCCEEDED'),'SUCCEEDED');wire=self.cmd.model_dump_json();cmd=CaptureCommand.model_validate_json(wire)
        self.assertTrue(self.l.reserve(cmd,self.now,2));self.assertTrue(self.l.persist(cmd.capture_id,b'synthetic fixture'));self.assertEqual(self.l.state('cap')[0],'PERSISTED')
if __name__=='__main__':
    suite=unittest.defaultTestLoader.loadTestsFromTestCase(Tests);r=unittest.TextTestRunner(verbosity=2).run(suite)
    (P/'contract_results.json').write_text(json.dumps({'run':r.testsRun,'failures':len(r.failures),'errors':len(r.errors),'scope':'reference subset, simulated data, no hardware'},indent=2));raise SystemExit(not r.wasSuccessful())
