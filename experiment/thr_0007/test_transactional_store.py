import os, sqlite3, tempfile, unittest
from datetime import datetime, timedelta, timezone
from transactional_store import ApprovalError, CommitUnknown, DeterministicReject, DispatchCoordinator, StaleWriter, StoreError, TransactionalEventStore, canonical_hash

def iso(dt): return dt.astimezone(timezone.utc).isoformat().replace("+00:00","Z")

class TransactionalStoreTests(unittest.TestCase):
    def setUp(self):
        self.store=TransactionalEventStore()
        self.now=datetime(2030,1,1,tzinfo=timezone.utc)
        self.expiry=iso(self.now+timedelta(hours=1))
    def tearDown(self): self.store.close()
    def test_multi_event_command_is_all_or_nothing(self):
        def fail(n):
            if n==2:raise RuntimeError("injected mid-batch failure")
        self.store.before_insert_hook=fail
        with self.assertRaises(RuntimeError):
            self.store.append_command("cmd-atomic",[{"event_type":"A","payload":{"n":1}},{"event_type":"B","payload":{"n":2}},{"event_type":"C","payload":{"n":3}}],0)
        self.assertEqual(self.store.events(),[])
        self.assertIsNone(self.store.receipt("cmd-atomic"))
    def test_commit_ack_loss_reconciles_by_receipt_without_duplicate(self):
        self.store.after_commit_hook=lambda:(_ for _ in ()).throw(OSError("simulated acknowledgement loss"))
        first=self.store.append_command("cmd-ack",[{"event_type":"Committed","payload":{"ok":True}}],0)
        self.assertEqual(len(self.store.events()),1)
        self.store.after_commit_hook=None
        second=self.store.append_command("cmd-ack",[{"event_type":"Committed","payload":{"ok":True}}],0)
        self.assertEqual(first["event_ids"],second["event_ids"]);self.assertEqual(len(self.store.events()),1)
    def test_command_id_reuse_with_different_payload_rejected(self):
        self.store.append_command("cmd-same",[{"event_type":"A","payload":{"x":1}}],0)
        with self.assertRaises(Exception):
            self.store.append_command("cmd-same",[{"event_type":"A","payload":{"x":2}}],0)
    def test_stale_writer_compare_and_append_rejected(self):
        self.store.append_command("cmd-one",[{"event_type":"A","payload":{}}],0)
        with self.assertRaises(StaleWriter):self.store.append_command("cmd-stale",[{"event_type":"B","payload":{}}],0)
        self.assertEqual(len(self.store.events()),1)
    def create_approved_action(self,action_id="a1",approval_id="p1"):
        args={"text":"hello"};ah=canonical_hash(args);ih=canonical_hash("send hello")
        self.store.request_action(f"request-{action_id}",action_id,"send_message",ah,ih,self.store.latest_sequence())
        self.store.grant_approval(f"grant-{approval_id}",approval_id,action_id,"human",self.expiry,self.store.latest_sequence())
        return args,ah,ih
    def test_dispatch_started_and_approval_consumed_commit_before_executor(self):
        args,_,ih=self.create_approved_action();observed=[];co=DispatchCoordinator(self.store)
        def executor(value):
            observed.append(not self.store.conn.in_transaction)
            self.assertEqual(self.store.dispatch_state("a1"),"unknown")
            return {"sent":value["text"]}
        result=co.dispatch("a1","send_message",args,ih,"p1",executor,"dispatch-a1",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(result["outcome"],"succeeded");self.assertEqual(observed,[True])
        self.assertEqual(self.store.dispatch_state("a1"),"succeeded")
        self.assertEqual([e["event_type"] for e in self.store.events("a1")],["ActionRequested","ApprovalGranted","ApprovalConsumed","DispatchStarted","ToolCallOutcome"])
    def test_approval_reuse_after_restart_is_rejected(self):
        args,_,ih=self.create_approved_action()
        self.store.prepare_dispatch("dispatch-first","a1","send_message",canonical_hash(args),ih,"p1",self.store.latest_sequence(),now=iso(self.now))
        with tempfile.TemporaryDirectory() as tmp:
            path=os.path.join(tmp,"events.db");target=sqlite3.connect(path)
            try:self.store.conn.backup(target)
            finally:target.close()
            reopened=TransactionalEventStore(path)
            try:
                with self.assertRaises(ApprovalError):
                    reopened.prepare_dispatch("dispatch-again","a1","send_message",canonical_hash(args),ih,"p1",reopened.latest_sequence(),now=iso(self.now))
            finally:reopened.close()
    def test_two_coordinators_cannot_consume_same_approval(self):
        args,_,ih=self.create_approved_action();c1=DispatchCoordinator(self.store,"w1");c2=DispatchCoordinator(self.store,"w2");calls=[]
        c1.dispatch("a1","send_message",args,ih,"p1",lambda a:calls.append("first") or "ok","dispatch-first",self.store.latest_sequence(),now=iso(self.now))
        with self.assertRaises(ApprovalError):
            c2.dispatch("a1","send_message",args,ih,"p1",lambda a:calls.append("second") or "ok","dispatch-second",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(calls,["first"])
    def test_instruction_or_args_change_invalidates_approval(self):
        args,_,ih=self.create_approved_action()
        with self.assertRaises(ApprovalError):
            self.store.prepare_dispatch("mutated-args","a1","send_message",canonical_hash({"text":"changed"}),ih,"p1",self.store.latest_sequence(),now=iso(self.now))
        with self.assertRaises(ApprovalError):
            self.store.prepare_dispatch("mutated-instruction","a1","send_message",canonical_hash(args),canonical_hash("new instruction"),"p1",self.store.latest_sequence(),now=iso(self.now))
    def test_expired_approval_rejected(self):
        args,_,ih=self.create_approved_action();later=iso(self.now+timedelta(hours=2))
        with self.assertRaises(ApprovalError):
            self.store.prepare_dispatch("expired","a1","send_message",canonical_hash(args),ih,"p1",self.store.latest_sequence(),now=later)
    def test_unclassified_executor_exception_becomes_unknown_and_not_reusable(self):
        args,_,ih=self.create_approved_action();co=DispatchCoordinator(self.store)
        result=co.dispatch("a1","send_message",args,ih,"p1",lambda _:(_ for _ in ()).throw(RuntimeError("network broke")),"dispatch-a1",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(result["outcome"],"unknown");self.assertEqual(self.store.dispatch_state("a1"),"unknown")
        with self.assertRaises(ApprovalError):
            self.store.prepare_dispatch("reuse","a1","send_message",canonical_hash(args),ih,"p1",self.store.latest_sequence(),now=iso(self.now))
    def test_outcome_persistence_failure_does_not_revert_dispatch_or_retry(self):
        args,_,ih=self.create_approved_action();co=DispatchCoordinator(self.store);calls=[]
        original=self.store.record_outcome
        self.store.record_outcome=lambda *a,**k:(_ for _ in ()).throw(OSError("outcome store unavailable"))
        with self.assertRaises(CommitUnknown):
            co.dispatch("a1","send_message",args,ih,"p1",lambda _:calls.append("executed") or "ok","dispatch-a1",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(calls,["executed"]);self.assertEqual(self.store.dispatch_state("a1"),"unknown");self.assertTrue(co.halted)
        with self.assertRaises(StoreError):
            co.dispatch("a1","send_message",args,ih,"p1",lambda _:calls.append("duplicate"),"dispatch-again",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(calls,["executed"]);self.store.record_outcome=original
    def test_deterministic_reject_is_recorded_separately(self):
        args,_,ih=self.create_approved_action()
        result=DispatchCoordinator(self.store).dispatch("a1","send_message",args,ih,"p1",lambda _:(_ for _ in ()).throw(DeterministicReject("validation denied")),"dispatch-a1",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(result["outcome"],"rejected");self.assertEqual(self.store.dispatch_state("a1"),"rejected")
    def test_event_ids_are_stable_for_same_command_receipt(self):
        events=[{"event_type":"A","payload":{}},{"event_type":"B","payload":{}}]
        first=self.store.append_command("cmd-stable",events,0);again=self.store.append_command("cmd-stable",events,0)
        self.assertEqual(first["event_ids"],again["event_ids"]);self.assertEqual(first["event_ids"],["cmd-stable:0001","cmd-stable:0002"])


    def test_same_dispatch_command_replay_never_calls_executor_twice(self):
        args,_,ih=self.create_approved_action();co=DispatchCoordinator(self.store);calls=[]
        first=co.dispatch("a1","send_message",args,ih,"p1",lambda _:calls.append("first") or "ok",
                          "dispatch-same",self.store.latest_sequence(),now=iso(self.now))
        replay=co.dispatch("a1","send_message",args,ih,"p1",lambda _:calls.append("duplicate"),
                           "dispatch-same",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(first["outcome"],"succeeded")
        self.assertTrue(replay["replayed"]);self.assertFalse(replay["executor_called"])
        self.assertEqual(calls,["first"])

    def test_dispatch_commit_ack_loss_is_reconciled_before_single_executor_call(self):
        args,_,ih=self.create_approved_action();co=DispatchCoordinator(self.store);calls=[]
        self.store.after_commit_hook=lambda:(_ for _ in ()).throw(OSError("lost commit acknowledgement"))
        result=co.dispatch("a1","send_message",args,ih,"p1",lambda _:calls.append("called") or "ok",
                           "dispatch-ack",self.store.latest_sequence(),now=iso(self.now))
        self.assertEqual(result["outcome"],"succeeded")
        self.assertEqual(calls,["called"])
        self.assertEqual(self.store.dispatch_state("a1"),"succeeded")

    def test_stale_writer_is_rejected_before_external_executor(self):
        args,_,ih=self.create_approved_action();calls=[]
        stale=self.store.latest_sequence()
        self.store.append_command("intervening-command",[{"event_type":"Other","payload":{}}],stale)
        with self.assertRaises(StaleWriter):
            DispatchCoordinator(self.store).dispatch(
                "a1","send_message",args,ih,"p1",lambda _:calls.append("called"),
                "dispatch-stale",stale,now=iso(self.now))
        self.assertEqual(calls,[])
        self.assertEqual(self.store.dispatch_state("a1"),"not_dispatched")

if __name__=="__main__":unittest.main()
