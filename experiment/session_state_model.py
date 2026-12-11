"""Pure in-memory session-resume state experiment for THR-0006.

This is a design probe, not production code and not a real Runtime integration.
It deliberately keeps capability, dispatch, verification and reconciliation
as separate append-only events and state dimensions.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any


class StateConflict(RuntimeError):
    pass


@dataclass
class Session:
    session_id: str
    runtime_id: str
    capability_resume: bool | None = None
    dispatch_state: str = "not_requested"
    # not_checked is distinct from unknown: the former is initial absence of
    # an observation; the latter is an unresolved state after an operation.
    observed_state: str = "not_checked"
    resume_action_ids: set[str] = field(default_factory=set)


class SessionStateModel:
    def __init__(self) -> None:
        self.sessions: dict[str, Session] = {}
        self.events: list[dict[str, Any]] = []
        self._event_ids: set[str] = set()

    def _append(self, event_id: str, event_type: str, **payload: Any) -> dict[str, Any]:
        if event_id in self._event_ids:
            raise StateConflict(f"duplicate EventId: {event_id}")
        event = {
            "event_sequence": len(self.events) + 1,
            "event_id": event_id,
            "event_type": event_type,
            **payload,
        }
        self.events.append(event)
        self._event_ids.add(event_id)
        return event

    def register_session(self, session_id: str, runtime_id: str) -> None:
        if session_id in self.sessions:
            raise StateConflict(f"duplicate SessionId: {session_id}")
        self.sessions[session_id] = Session(session_id, runtime_id)
        self._append(
            f"evt-register-{session_id}", "SessionRegistered",
            session_id=session_id, runtime_id=runtime_id,
        )

    def record_capability(self, session_id: str, *, supports_resume: bool) -> None:
        session = self.sessions[session_id]
        session.capability_resume = supports_resume
        self._append(
            f"evt-capability-{session_id}", "RuntimeCapabilityObserved",
            session_id=session_id, runtime_id=session.runtime_id,
            supports_resume=supports_resume,
        )

    def dispatch_resume(self, session_id: str, *, action_id: str,
                        process_run_id: str, result: str) -> None:
        session = self.sessions[session_id]
        if session.capability_resume is not True:
            raise StateConflict("resume capability has not been confirmed")
        if session.observed_state == "unknown":
            raise StateConflict("unknown Session state must be reconciled before another dispatch")
        if action_id in session.resume_action_ids:
            raise StateConflict("ActionId already used; duplicate dispatch rejected")
        if result not in {"accepted", "rejected", "unknown"}:
            raise ValueError("invalid dispatch result")
        session.resume_action_ids.add(action_id)
        session.dispatch_state = result
        if result == "unknown":
            session.observed_state = "unknown"
        self._append(
            f"evt-dispatch-{action_id}", "ResumeDispatchResult",
            session_id=session_id, runtime_id=session.runtime_id,
            process_run_id=process_run_id, action_id=action_id,
            dispatch_result=result,
        )

    def verify_session(self, session_id: str, *, query_id: str,
                       process_run_id: str, source_runtime_id: str,
                       result: str, fresh: bool, authoritative: bool) -> None:
        session = self.sessions[session_id]
        if result not in {"running", "stopped", "unknown"}:
            raise ValueError("invalid verification result")
        accepted = fresh and authoritative and source_runtime_id == session.runtime_id
        effective = result if accepted else "unknown"
        session.observed_state = effective
        self._append(
            f"evt-verify-{query_id}", "SessionVerificationObserved",
            session_id=session_id, runtime_id=session.runtime_id,
            process_run_id=process_run_id, query_id=query_id,
            source_runtime_id=source_runtime_id, query_result=result,
            fresh=fresh, authoritative=authoritative,
            accepted_as_evidence=accepted, effective_state=effective,
        )

    def reconcile_human(self, session_id: str, *, reconciliation_id: str,
                        checker: str, checked_at: str, evidence: str,
                        decision: str) -> None:
        if not all((checker.strip(), checked_at.strip(), evidence.strip())):
            raise ValueError("human reconciliation requires checker, time and evidence")
        if decision not in {"confirmed_running", "confirmed_stopped", "unresolved"}:
            raise ValueError("invalid human reconciliation decision")
        session = self.sessions[session_id]
        session.observed_state = {
            "confirmed_running": "running",
            "confirmed_stopped": "stopped",
            "unresolved": "unknown",
        }[decision]
        self._append(
            f"evt-reconcile-{reconciliation_id}", "SessionUnknownStateReconciled",
            session_id=session_id, runtime_id=session.runtime_id,
            checker=checker, checked_at=checked_at,
            evidence=evidence, decision=decision,
            effective_state=session.observed_state,
        )

    def can_start_new_session(self, old_session_id: str) -> bool:
        return self.sessions[old_session_id].observed_state == "stopped"

    def events_of(self, event_type: str) -> list[dict[str, Any]]:
        return [e for e in self.events if e["event_type"] == event_type]
