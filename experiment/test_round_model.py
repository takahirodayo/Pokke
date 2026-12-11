"""Tests for dynamic Round membership and role-based completion."""
from __future__ import annotations

import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from round_model import Round, RoundConflict


class RoundModelTests(unittest.TestCase):
    def test_two_members_can_complete_two_required_roles(self):
        r = Round("round-1", {"design", "review"})
        r.assign("member-A", "design")
        r.assign("member-B", "review")
        r.submit("member-A", "msg-1", "design proposal")
        self.assertFalse(r.is_complete())
        r.submit("member-B", "msg-2", "review result")
        self.assertTrue(r.is_complete())

    def test_four_members_and_optional_role_do_not_require_fixed_three(self):
        r = Round("round-2", {"design", "review"})
        r.assign("member-A", "design")
        r.assign("member-B", "review")
        r.assign("member-C", "observer")
        r.assign("member-D", "summarizer")
        r.submit("member-A", "msg-3", "design")
        r.submit("member-B", "msg-4", "review")
        self.assertTrue(r.is_complete())
        self.assertEqual(r.status()["assigned_members"], 4)

    def test_missing_required_role_keeps_round_incomplete(self):
        r = Round("round-3", {"design", "review", "security"})
        r.assign("member-A", "design")
        r.assign("member-B", "review")
        r.submit("member-A", "msg-5", "design")
        r.submit("member-B", "msg-6", "review")
        self.assertFalse(r.is_complete())
        self.assertEqual(r.missing_required_roles(), {"security"})

    def test_optional_role_is_not_a_completion_requirement(self):
        r = Round("round-4", {"design", "review"})
        r.assign("member-A", "design")
        r.assign("member-B", "review")
        r.assign("member-C", "optional-advisor")
        r.submit("member-A", "msg-7", "design")
        r.submit("member-B", "msg-8", "review")
        self.assertTrue(r.is_complete())

    def test_duplicate_message_and_member_submission_are_rejected(self):
        r = Round("round-5", {"design", "review"})
        r.assign("member-A", "design")
        r.assign("member-B", "review")
        r.submit("member-A", "msg-9", "design")
        with self.assertRaises(RoundConflict):
            r.submit("member-B", "msg-9", "review")
        with self.assertRaises(RoundConflict):
            r.submit("member-A", "msg-10", "second submission")

    def test_unassigned_member_cannot_submit(self):
        r = Round("round-6", {"design"})
        with self.assertRaises(RoundConflict):
            r.submit("member-X", "msg-11", "unassigned")


if __name__ == "__main__":
    unittest.main(verbosity=2)
