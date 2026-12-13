"""Transactional reference model for THR-0007 EventStore safety contracts."""
from __future__ import annotations
import hashlib, json, sqlite3, threading
from datetime import datetime, timezone
from typing import Callable

class StoreError(RuntimeError): pass
class DuplicateCommand(StoreError): pass
class StaleWriter(StoreError): pass
class CommitUnknown(StoreError): pass
class ApprovalError(StoreError): pass
class DeterministicReject(RuntimeError):
    """Executor contract guarantees that no side effect occurred."""

def canonical_hash(value: object) -> str:
    encoded=json.dumps(value,ensure_ascii=False,sort_keys=True,separators=(",",":"),allow_nan=False)
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()

def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00","Z")

class TransactionalEventStore:
    """SQLite append-only event store with command receipts and compare-and-append."""
    def __init__(self,path: str=":memory:") -> None:
        self._lock=threading.RLock()
        self.conn=sqlite3.connect(path,check_same_thread=False,isolation_level=None,timeout=5.0)
        self.conn.execute("PRAGMA foreign_keys = ON")
        self.conn.execute("PRAGMA recursive_triggers = ON")
        self.conn.executescript("""
        CREATE TABLE IF NOT EXISTS events(
          seq INTEGER PRIMARY KEY AUTOINCREMENT,event_id TEXT NOT NULL UNIQUE,
          command_id TEXT NOT NULL,ordinal INTEGER NOT NULL,event_type TEXT NOT NULL,
          action_id TEXT,payload TEXT NOT NULL CHECK(json_valid(payload) AND json_type(payload)='object'),
          UNIQUE(command_id,ordinal));
        CREATE INDEX IF NOT EXISTS ix_events_action ON events(action_id) WHERE action_id IS NOT NULL;
        CREATE UNIQUE INDEX IF NOT EXISTS ux_dispatch_started_action ON events(action_id)
          WHERE event_type='DispatchStarted' AND action_id IS NOT NULL;
        CREATE TABLE IF NOT EXISTS command_receipts(
          command_id TEXT PRIMARY KEY,request_hash TEXT NOT NULL,first_seq INTEGER,last_seq INTEGER,event_ids TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS actions(
          action_id TEXT PRIMARY KEY,tool TEXT NOT NULL,args_hash TEXT NOT NULL,
          instruction_hash TEXT NOT NULL,requested_event_id TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS approvals(
          approval_id TEXT PRIMARY KEY,action_id TEXT NOT NULL REFERENCES actions(action_id),
          tool TEXT NOT NULL,args_hash TEXT NOT NULL,instruction_hash TEXT NOT NULL,
          approver TEXT NOT NULL,expires_at TEXT NOT NULL,granted_event_id TEXT NOT NULL,
          consumed_by_action_id TEXT UNIQUE);
        CREATE TRIGGER IF NOT EXISTS events_no_update BEFORE UPDATE ON events
          BEGIN SELECT RAISE(ABORT,'append-only'); END;
        CREATE TRIGGER IF NOT EXISTS events_no_delete BEFORE DELETE ON events
          BEGIN SELECT RAISE(ABORT,'append-only'); END;
        """)
        self.after_commit_hook: Callable[[],None] | None=None
        self.before_insert_hook: Callable[[int],None] | None=None

    def close(self): self.conn.close()
    def latest_sequence(self)->int:
        return int(self.conn.execute("SELECT COALESCE(MAX(seq),0) FROM events").fetchone()[0])
    def receipt(self,command_id:str)->dict|None:
        r=self.conn.execute("SELECT command_id,request_hash,first_seq,last_seq,event_ids FROM command_receipts WHERE command_id=?",(command_id,)).fetchone()
        return None if r is None else {"command_id":r[0],"request_hash":r[1],"first_seq":r[2],"last_seq":r[3],"event_ids":json.loads(r[4])}
    def _existing_receipt(self,command_id,request_hash):
        r=self.receipt(command_id)
        if r is not None and r["request_hash"]!=request_hash: raise DuplicateCommand("command_id reused with a different request hash")
        return r
    def _insert_events(self,cursor,command_id,request_hash,events,expected_sequence):
        existing=self._existing_receipt(command_id,request_hash)
        if existing is not None:return existing
        actual=int(cursor.execute("SELECT COALESCE(MAX(seq),0) FROM events").fetchone()[0])
        if actual!=expected_sequence:raise StaleWriter(f"expected sequence {expected_sequence}, found {actual}")
        ids=[]; seqs=[]
        for ordinal,event in enumerate(events,start=1):
            if self.before_insert_hook:self.before_insert_hook(ordinal)
            eid=f"{command_id}:{ordinal:04d}"; payload=event.get("payload",{})
            if not isinstance(payload,dict):raise ValueError("event payload must be an object")
            encoded=json.dumps(payload,ensure_ascii=False,sort_keys=True,separators=(",",":"),allow_nan=False)
            cursor.execute("INSERT INTO events(event_id,command_id,ordinal,event_type,action_id,payload) VALUES(?,?,?,?,?,?)",
              (eid,command_id,ordinal,event["event_type"],event.get("action_id"),encoded))
            ids.append(eid);seqs.append(int(cursor.execute("SELECT last_insert_rowid()").fetchone()[0]))
        first=min(seqs) if seqs else None;last=max(seqs) if seqs else None
        cursor.execute("INSERT INTO command_receipts(command_id,request_hash,first_seq,last_seq,event_ids) VALUES(?,?,?,?,?)",
          (command_id,request_hash,first,last,json.dumps(ids)))
        return {"command_id":command_id,"request_hash":request_hash,"first_seq":first,"last_seq":last,"event_ids":ids}
    def _run_transaction(self,command_id,request,expected_sequence,domain_mutation=None):
        rh=canonical_hash(request)
        with self._lock:
            try:
                self.conn.execute("BEGIN IMMEDIATE")
                old=self._existing_receipt(command_id,rh)
                if old is not None:
                    self.conn.execute("ROLLBACK")
                    return {**old, "replayed": True}
                receipt=self._insert_events(self.conn,command_id,rh,request["events"],expected_sequence)
                if domain_mutation:domain_mutation(self.conn,receipt)
                self.conn.execute("COMMIT")
            except Exception:
                if self.conn.in_transaction:self.conn.execute("ROLLBACK")
                try:committed=self._existing_receipt(command_id,rh)
                except Exception as err:raise CommitUnknown(f"cannot reconcile command {command_id}") from err
                if committed is not None:return {**committed, "replayed": False}
                raise
            if self.after_commit_hook:
                try:self.after_commit_hook()
                except Exception as exc:
                    try:committed=self._existing_receipt(command_id,rh)
                    except Exception as err:raise CommitUnknown(f"commit acknowledgement unknown for {command_id}") from err
                    if committed is None:raise CommitUnknown(f"commit outcome unknown for {command_id}") from exc
                    return {**committed, "replayed": False}
            return {**receipt, "replayed": False}
    def append_command(self,command_id,events,expected_sequence):
        return self._run_transaction(command_id,{"events":events},expected_sequence)
    def request_action(self,command_id,action_id,tool,args_hash,instruction_hash,expected_sequence):
        if not all(isinstance(v,str) and v.strip() for v in (command_id,action_id,tool,args_hash,instruction_hash)):
            raise ValueError("command, action, tool and hashes are required")
        event={"event_type":"ActionRequested","action_id":action_id,"payload":{"action_id":action_id,"tool":tool,"args_hash":args_hash,"instruction_hash":instruction_hash}}
        request={"action_id":action_id,"tool":tool,"args_hash":args_hash,"instruction_hash":instruction_hash,"events":[event]}
        def mutate(conn,receipt):
            conn.execute("INSERT INTO actions(action_id,tool,args_hash,instruction_hash,requested_event_id) VALUES(?,?,?,?,?)",
              (action_id,tool,args_hash,instruction_hash,receipt["event_ids"][0]))
        return self._run_transaction(command_id,request,expected_sequence,mutate)
    def grant_approval(self,command_id,approval_id,action_id,approver,expires_at,expected_sequence):
        action=self.conn.execute("SELECT tool,args_hash,instruction_hash FROM actions WHERE action_id=?",(action_id,)).fetchone()
        if action is None:raise ApprovalError("unknown action")
        if not approval_id.strip() or not approver.strip():raise ApprovalError("approval id and approver required")
        event={"event_type":"ApprovalGranted","action_id":action_id,"payload":{"approval_id":approval_id,"action_id":action_id,"approver":approver,"expires_at":expires_at,"tool":action[0],"args_hash":action[1],"instruction_hash":action[2]}}
        request={"approval_id":approval_id,"action_id":action_id,"approver":approver,"expires_at":expires_at,"events":[event]}
        def mutate(conn,receipt):
            conn.execute("INSERT INTO approvals(approval_id,action_id,tool,args_hash,instruction_hash,approver,expires_at,granted_event_id) VALUES(?,?,?,?,?,?,?,?)",
              (approval_id,action_id,action[0],action[1],action[2],approver,expires_at,receipt["event_ids"][0]))
        return self._run_transaction(command_id,request,expected_sequence,mutate)
    def prepare_dispatch(self,command_id,action_id,tool,args_hash,instruction_hash,approval_id,expected_sequence,now=None):
        now=now or utc_now()
        action=self.conn.execute("SELECT tool,args_hash,instruction_hash FROM actions WHERE action_id=?",(action_id,)).fetchone()
        if action is None:raise ApprovalError("unknown action")
        if (action[0],action[1],action[2])!=(tool,args_hash,instruction_hash):raise ApprovalError("action target or content changed")
        approval=self.conn.execute("SELECT action_id,tool,args_hash,instruction_hash,expires_at,consumed_by_action_id FROM approvals WHERE approval_id=?",(approval_id,)).fetchone()
        if approval is None:raise ApprovalError("approval not found")
        if (approval[0],approval[1],approval[2],approval[3])!=(action_id,tool,args_hash,instruction_hash):raise ApprovalError("approval binding mismatch")
        events=[
          {"event_type":"ApprovalConsumed","action_id":action_id,"payload":{"approval_id":approval_id,"action_id":action_id}},
          {"event_type":"DispatchStarted","action_id":action_id,"payload":{"action_id":action_id,"tool":tool,"args_hash":args_hash,"instruction_hash":instruction_hash,"approval_id":approval_id}}]
        request={"action_id":action_id,"tool":tool,"args_hash":args_hash,"instruction_hash":instruction_hash,"approval_id":approval_id,"events":events}
        # A retry with the same command id must reconcile the existing receipt before
        # checking consumption/expiry; it must never invoke the executor again.
        replay=self._existing_receipt(command_id,canonical_hash(request))
        if replay is not None:return {**replay, "replayed": True}
        if approval[5] is not None:raise ApprovalError("approval already consumed")
        if approval[4]<=now:raise ApprovalError("approval expired")
        def mutate(conn,receipt):
            changed=conn.execute("UPDATE approvals SET consumed_by_action_id=? WHERE approval_id=? AND consumed_by_action_id IS NULL",(action_id,approval_id)).rowcount
            if changed!=1:raise ApprovalError("approval concurrently consumed")
        return self._run_transaction(command_id,request,expected_sequence,mutate)
    def record_outcome(self,command_id,action_id,outcome,detail=""):
        if outcome not in ("succeeded","rejected","unknown"):raise ValueError("invalid outcome")
        e={"event_type":"ToolCallOutcome","action_id":action_id,"payload":{"action_id":action_id,"outcome":outcome,"detail":detail}}
        return self.append_command(command_id,[e],self.latest_sequence())
    def dispatch_state(self,action_id):
        rows=self.conn.execute("SELECT event_type,payload FROM events WHERE action_id=? ORDER BY seq",(action_id,)).fetchall()
        if not any(r[0]=="DispatchStarted" for r in rows):return "not_dispatched"
        outcomes=[json.loads(r[1])["outcome"] for r in rows if r[0]=="ToolCallOutcome"]
        return outcomes[-1] if outcomes else "unknown"
    def events(self,action_id=None):
        sql="SELECT seq,event_id,command_id,event_type,action_id,payload FROM events"
        rows=self.conn.execute(sql+" ORDER BY seq").fetchall() if action_id is None else self.conn.execute(sql+" WHERE action_id=? ORDER BY seq",(action_id,)).fetchall()
        return [{"seq":r[0],"event_id":r[1],"command_id":r[2],"event_type":r[3],"action_id":r[4],"payload":json.loads(r[5])} for r in rows]

class DispatchCoordinator:
    """Single-process reference; external execution is outside the DB transaction."""
    def __init__(self,store,writer_id="writer-1"):self.store=store;self.writer_id=writer_id;self.halted=False
    def dispatch(self,action_id,tool,args,instruction_hash,approval_id,executor,command_id,expected_sequence,now=None):
        if self.halted:raise StoreError("coordinator halted; reconstruct before continuing")
        args_hash=canonical_hash(args)
        dispatch_receipt=self.store.prepare_dispatch(command_id,action_id,tool,args_hash,instruction_hash,approval_id,expected_sequence,now=now)
        if dispatch_receipt.get("replayed"):
            return {"action_id":action_id,"outcome":self.store.dispatch_state(action_id),
                    "replayed":True,"executor_called":False}
        if self.store.conn.in_transaction:
            self.halted=True;raise StoreError("refusing executor call inside a DB transaction")
        try:output=executor(args)
        except DeterministicReject as exc:outcome,detail="rejected",str(exc)
        except Exception as exc:outcome,detail="unknown",f"{type(exc).__name__}: {exc}"
        else:outcome,detail="succeeded",json.dumps(output,ensure_ascii=False,sort_keys=True,default=str)
        try:self.store.record_outcome(f"{command_id}:outcome",action_id,outcome,detail)
        except Exception as exc:
            self.halted=True
            raise CommitUnknown("outcome persistence failed; coordinator halted, no redispatch") from exc
        return {"action_id":action_id,"outcome":outcome,"detail":detail}
