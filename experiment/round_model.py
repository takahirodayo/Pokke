"""Minimal Round/submission model probe: member count is not fixed."""
from __future__ import annotations

from dataclasses import dataclass, field


class RoundConflict(RuntimeError):
    pass


@dataclass
class Round:
    round_id: str
    required_roles: set[str]
    assignments: dict[str, str] = field(default_factory=dict)  # MemberId -> Role
    submissions: dict[str, tuple[str, str]] = field(default_factory=dict)  # MemberId -> (MessageId, body)
    message_ids: set[str] = field(default_factory=set)

    def assign(self, member_id: str, role: str) -> None:
        if member_id in self.assignments:
            raise RoundConflict(f"MemberId already assigned in this Round: {member_id}")
        self.assignments[member_id] = role

    def submit(self, member_id: str, message_id: str, body: str) -> None:
        if member_id not in self.assignments:
            raise RoundConflict("unassigned member cannot submit to this Round")
        if message_id in self.message_ids:
            raise RoundConflict(f"duplicate MessageId: {message_id}")
        if member_id in self.submissions:
            raise RoundConflict(f"member already submitted in this Round: {member_id}")
        self.message_ids.add(message_id)
        self.submissions[member_id] = (message_id, body)

    def missing_required_roles(self) -> set[str]:
        submitted_roles = {
            self.assignments[member_id]
            for member_id in self.submissions
        }
        return self.required_roles - submitted_roles

    def is_complete(self) -> bool:
        return not self.missing_required_roles()

    def status(self) -> dict[str, object]:
        return {
            "round_id": self.round_id,
            "assigned_members": len(self.assignments),
            "submitted_members": len(self.submissions),
            "missing_required_roles": sorted(self.missing_required_roles()),
            "complete": self.is_complete(),
        }
