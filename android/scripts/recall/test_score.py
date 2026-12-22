# SPDX-License-Identifier: AGPL-3.0-only
import copy
import unittest

from score import audit, score, check_disjoint


def source(name, status="active"):
    return dict(projectId="p", docId=name, rootId="root-" + name, revision=7, sourceVersion=2,
                text="已批准。", status=status, kind="decision")


class RecallScoreTest(unittest.TestCase):
    def setUp(self):
        self.doc = source("current")
        self.bad = source("expired", "expired")
        self.other = source("unrelated")
        self.case = dict(id="opaque", category="exact", projectId="p", question="审批进度？",
                         sources=[self.other, self.bad, self.doc])
        self.gold = dict(id="opaque", expectedDocId="current", expectedRevision=7,
                         forbiddenDocIds=["expired"], strategy="cite", answer="已批准", reason="active")
        self.result = dict(id="opaque", hits=[self.other, self.doc], strategy="cite",
                           citation=self.doc, elapsedMs=7.5)

    def run_score(self):
        return score([self.case], [self.gold], [self.result])["rows"][0]

    def test_rank_and_order(self):
        self.case["sources"].reverse()
        self.assertEqual(2, self.run_score()["firstRank"])
        self.assertTrue(self.run_score()["passed"])

    def test_misattribution_cancels_match(self):
        for field, value in [("revision", 6), ("sourceVersion", 1), ("projectId", "q"),
                             ("rootId", "other"), ("docId", "unknown"), ("revision", True)]:
            with self.subTest(field=field):
                self.result["citation"] = dict(self.doc, **{field: value})
                self.assertFalse(self.run_score()["passed"])
        self.result["citation"] = self.other
        self.assertFalse(self.run_score()["passed"])

    def test_forbidden_any_rank(self):
        self.result["hits"] += [self.other, self.bad]
        row = self.run_score()
        self.assertIn("FORBIDDEN", row["errors"])
        self.assertFalse(row["passed"])

    def test_abstain(self):
        self.gold.update(expectedDocId=None, expectedRevision=None, answer=None, strategy="abstain",
                         reason="revoked", forbiddenDocIds=["expired", "current", "unrelated"])
        self.case["sources"] = [self.bad, source("current", "revoked"), source("unrelated", "expired")]
        self.assertFalse(self.run_score()["passed"])
        self.result.update(strategy="abstain", citation=None, hits=[])
        self.assertTrue(self.run_score()["passed"])
        self.result.update(answer="未经证实的事实")
        self.assertFalse(self.run_score()["passed"])

    def test_missing_is_not_abstention_or_zero_latency(self):
        result = score([self.case], [self.gold], [])
        self.assertEqual(1, result["queries"])
        self.assertFalse(result["rows"][0]["passed"])
        self.assertIsNone(result["p95Ms"])
        self.assertEqual(0, result["timed"])

    def test_false_citations_disclosed_separately(self):
        self.gold.update(expectedDocId=None, expectedRevision=None, answer=None, strategy="abstain",
                         reason="conflict", forbiddenDocIds=["expired", "current", "unrelated"])
        self.doc["status"] = "conflict"
        self.other["status"] = "superseded"
        report = score([self.case], [self.gold], [self.result])
        self.assertEqual(1, report["falseCitations"])
        self.assertEqual(1.0, report["falseCitationRate"])
        self.assertEqual(1, report["unsafeQueries"])
        self.assertEqual(0, report["correctAbstentions"])

    def test_no_hit_cannot_pass_by_citing_gold(self):
        self.result["hits"] = []
        row = self.run_score()
        self.assertTrue(row["noResult"])
        self.assertFalse(row["passed"])
        self.assertIsNone(row["firstRank"])

    def test_duplicate_root_and_wrong_answer(self):
        self.result.update(hits=[self.doc, self.doc], answer="未批准")
        row = self.run_score()
        self.assertIn("DUPLICATE_ROOT", row["errors"])
        self.assertIn("WRONG_VALUE", row["errors"])
        self.assertFalse(row["passed"])

    def test_coverage_and_nearest_rank(self):
        cases, gold, results = [], [], []
        for i in range(21):
            name = f"case{i}"
            cases.append(dict(self.case, id=name))
            gold.append(dict(self.gold, id=name))
            results.append(dict(self.result, id=name, elapsedMs=i if i else None))
        report = score(cases, gold, list(reversed(results)))
        self.assertEqual((20, 10, 19), (report["timed"], report["p50Ms"], report["p95Ms"]))

    def test_bad_inputs(self):
        with self.assertRaises(ValueError):
            score([self.case], [self.gold], [self.result, self.result])
        with self.assertRaises(ValueError):
            score([self.case], [self.gold], [dict(self.result, elapsedMs=-1)])
        with self.assertRaises(ValueError):
            audit([self.case], [dict(self.gold, expectedRevision=9)])
        with self.assertRaises(ValueError):
            audit([self.case], [dict(self.gold, forbiddenDocIds=[])])
        with self.assertRaises(ValueError):
            audit([self.case], [dict(self.gold, answer="未批准")])
        clone = copy.deepcopy(self.case)
        clone["id"] = "different"
        with self.assertRaises(ValueError):
            check_disjoint([self.case], [clone])


if __name__ == "__main__":
    unittest.main()
