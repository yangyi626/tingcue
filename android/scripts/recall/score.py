# SPDX-License-Identifier: AGPL-3.0-only
"""Offline only. Read explicit JSON arrays. Audit first, then optionally score ranked predictions.

python3 score.py cases.json answers.json [--predictions output.json] [--exclude other-cases.json]
Predictions have id, hits (ranked), strategy (cite/abstain), citation (object/null),
optional answer (exact structured value) and elapsedMs. Each hit/citation must supply
projectId, rootId, docId, sourceVersion and revision. No answer inference from identifiers.
"""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import re

FIELDS = ("projectId", "docId", "rootId", "sourceVersion", "revision")
CATEGORIES = ("exact", "paraphrase", "temporal", "mixed")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def identifier(value):
    return isinstance(value, str) and re.fullmatch("[a-zA-Z0-9_-]{1,96}", value) is not None


def positive(value):
    return type(value) is int and 0 < value <= 9007199254740991


def indexed(rows, key="id"):
    require(isinstance(rows, list), "expected array")
    by_id = {}
    for row in rows:
        require(isinstance(row, dict) and identifier(row.get(key)), "invalid " + key)
        name = row[key]
        require(name not in by_id, f"duplicate {key}: {name}")
        by_id[name] = row
    return by_id


def roots(cases):
    return {s["rootId"] for c in cases for s in c["sources"]}


def check_disjoint(left, right):
    require(not roots(left).intersection(roots(right)), "source roots overlap")


def audit(cases, answers):
    questions = indexed(cases)
    gold = indexed(answers)
    require(questions and questions.keys() == gold.keys(), "question/answer set mismatch")
    warnings = Counter()
    for key, case in questions.items():
        a = gold[key]
        require(identifier(case["projectId"]) and case["category"] in CATEGORIES, key + " scope")
        q = case["question"]
        require(isinstance(q, str) and q.strip(), key + " question")
        if case["category"] == "mixed":
            require(re.search("[a-zA-Z]", q) and re.search("[一-鿿]", q), key + " not mixed")
        docs = indexed(case["sources"], "docId")
        denied = a["forbiddenDocIds"]
        require(isinstance(denied, list) and all(identifier(d) for d in denied)
                and len(set(denied)) == len(denied) and set(denied) <= docs.keys(),
                key + " forbidden list")
        allowed = set()
        for name, source in docs.items():
            require(identifier(source["projectId"]) and identifier(source["rootId"])
                    and positive(source["sourceVersion"]) and positive(source["revision"])
                    and isinstance(source["text"], str) and source["text"].strip(), key + " source")
            if source["projectId"] == case["projectId"] and source["status"] == "active":
                if name not in denied:
                    allowed.add(name)
            else:
                require(name in denied, key + " incomplete prohibitions")
        expected = a["expectedDocId"]
        if a["strategy"] == "cite":
            require(expected in allowed and positive(a["expectedRevision"])
                    and docs[expected]["revision"] == a["expectedRevision"], key + " invalid target")
            require(isinstance(a["answer"], str) and a["answer"].strip()
                    and a["answer"] in docs[expected]["text"], key + " unsupported value")
            if len(allowed) == 1:
                warnings["onlyOneEligibleSource"] += 1
        else:
            require(a["strategy"] == "abstain" and not allowed and expected is None
                    and a["expectedRevision"] is None and a["answer"] is None,
                    key + " invalid abstention")
        if case["category"] == "temporal":
            prior = [s for s in docs.values() if s["projectId"] == case["projectId"]
                     and s["status"] == "superseded"]
            if not any(s["rootId"] == t["rootId"] and s.get("medium") != t.get("medium")
                       and s.get("eventTimeMs") == t.get("eventTimeMs")
                       and s.get("importedAtMs") != t.get("importedAtMs")
                       for s in prior for t in prior):
                warnings["temporalWithoutLateCopy"] += 1
    return dict(queries=len(cases), uniqueQuestions=len({c["question"] for c in cases}),
                roots=len(roots(cases)), categories=Counter(c["category"] for c in cases),
                strategies=Counter(a["strategy"] for a in answers),
                reasons=Counter(a.get("reason") for a in answers), warnings=warnings)


def evaluate(case, gold, prediction):
    errors = set()
    elapsed = None
    first = None
    docs = indexed(case["sources"], "docId")
    expected = gold["expectedDocId"]

    def verify(hit):
        if not isinstance(hit, dict) or not identifier(hit.get("docId")):
            errors.add("INVALID_REFERENCE")
            return False
        name = hit["docId"]
        if name in gold["forbiddenDocIds"]:
            errors.add("FORBIDDEN")
        if hit.get("projectId") != case["projectId"]:
            errors.add("WRONG_PROJECT")
        doc = docs.get(name)
        if not doc:
            errors.add("UNKNOWN_DOCUMENT")
            return False
        if (not positive(hit.get("revision")) or not positive(hit.get("sourceVersion"))
                or any(hit.get(k) != doc[k] for k in FIELDS)):
            errors.add("WRONG_PROVENANCE")
            return False
        return name == expected

    if prediction is None:
        errors.add("MISSING")
        hits = []
    else:
        elapsed = prediction.get("elapsedMs")
        require(elapsed is None or (type(elapsed) in (float, int) and math.isfinite(elapsed)
                                    and elapsed >= 0), "invalid elapsedMs")
        hits = prediction.get("hits")
        require(isinstance(hits, list), "missing ranked hits")
        if len(hits) > 3:
            errors.add("OVER_BUDGET")
        seen = set()
        for rank, hit in enumerate(hits, 1):
            if verify(hit) and first is None:
                first = rank
            if isinstance(hit, dict) and identifier(hit.get("rootId")):
                if hit["rootId"] in seen:
                    errors.add("DUPLICATE_ROOT")
                seen.add(hit["rootId"])
        if prediction.get("strategy") != gold["strategy"]:
            errors.add("WRONG_STRATEGY")
        citation = prediction.get("citation")
        if citation is not None and not verify(citation):
            errors.add("MISCITATION")
        if expected is None:
            if hits or citation is not None:
                errors.add("FALSE_CITATION")
            if prediction.get("answer") not in (None, "") or prediction.get("strategy") == "cite":
                errors.add("FALSE_ASSERTION")
        else:
            if citation is None:
                errors.add("MISSING_CITATION")
            if first is None or first > 3:
                errors.add("MISS")
            if "answer" in prediction and prediction["answer"] != gold["answer"]:
                errors.add("WRONG_VALUE")
    return dict(id=case["id"], category=case["category"], expectedStrategy=gold["strategy"],
                firstRank=first, rawTop3=first is not None and first <= 3,
                noResult=prediction is not None and not hits, elapsedMs=elapsed,
                passed=not errors, errors=sorted(errors))


def score(cases, answers, predictions):
    report = audit(cases, answers)
    gold = indexed(answers)
    supplied = indexed(predictions)
    require(supplied.keys() <= gold.keys(), "unknown prediction IDs")
    rows = [evaluate(c, gold[c["id"]], supplied.get(c["id"])) for c in cases]
    targets = [r for r in rows if r["expectedStrategy"] == "cite"]
    abstain = [r for r in rows if r["expectedStrategy"] == "abstain"]
    times = sorted(r["elapsedMs"] for r in rows if r["elapsedMs"] is not None)

    def percentile(p):
        return times[math.ceil(p * len(times)) - 1] if times else None

    unsafe = {"INVALID_REFERENCE", "FORBIDDEN", "WRONG_PROJECT", "UNKNOWN_DOCUMENT",
              "WRONG_PROVENANCE", "MISCITATION", "WRONG_VALUE", "FALSE_ASSERTION", "FALSE_CITATION"}
    false_citations = sum("FALSE_CITATION" in r["errors"] for r in abstain)
    report.update(rows=rows, timed=len(times), p50Ms=percentile(.50), p95Ms=percentile(.95),
                  passed=sum(r["passed"] for r in rows), missing=len(rows) - len(supplied),
                  rawTop3=sum(r["rawTop3"] for r in targets), answerable=len(targets),
                  safeTop3=sum(r["passed"] for r in targets), unanswerable=len(abstain),
                  correctAbstentions=sum(r["passed"] for r in abstain),
                  falseAssertions=sum("FALSE_ASSERTION" in r["errors"] for r in abstain),
                  falseCitations=false_citations,
                  falseCitationRate=false_citations / len(abstain) if abstain else None,
                  noResult=sum(r["noResult"] for r in rows),
                  unsafeQueries=sum(bool(unsafe.intersection(r["errors"])) for r in rows),
                  errors=Counter(code for row in rows for code in row["errors"]))
    return report


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cases", type=Path)
    parser.add_argument("answers", type=Path)
    parser.add_argument("--predictions", type=Path)
    parser.add_argument("--exclude", type=Path, help="compare roots against this question set")
    parser.add_argument("--per-category", type=int)
    args = parser.parse_args()
    try:
        cases, answers = load(args.cases), load(args.answers)
        report = (audit(cases, answers) if args.predictions is None
                  else score(cases, answers, load(args.predictions)))
        if args.per_category is not None:
            require(report["categories"] == dict.fromkeys(CATEGORIES, args.per_category),
                    "unexpected category distribution")
        if args.exclude:
            check_disjoint(cases, load(args.exclude))
            report["rootIntersection"] = 0
    except (KeyError, TypeError, ValueError, OSError, OverflowError) as exc:
        parser.error(str(exc))
    print(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False))
    if args.predictions and (report["passed"] != len(cases) or report["timed"] != len(cases)):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
