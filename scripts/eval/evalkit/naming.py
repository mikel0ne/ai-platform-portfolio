"""Short stable codes for the prompt versions, and which models have a free tier that is enough for daily use."""
import re

from evalkit import load

NAMES = load.read_json(load.HERE / "evalkit/names.json")
SUFFIX = re.compile(r"(?:^|, )(?:umbral (?P<cut>[\d.,]+)|SURE ≥ (?P<sure>[\d.,]+)|repetición (?P<rep>\d+)|(?P<second>segunda pasada))")


def split(variant):
    """The version of the prompt, its threshold and which pass it was."""
    found = [m.groupdict() for m in SUFFIX.finditer(variant)]
    threshold = next((m["cut"] or m["sure"] for m in found if m["cut"] or m["sure"]), None)
    again = next(("2" if m["second"] else m["rep"] for m in found if m["second"] or m["rep"]), None)
    return SUFFIX.sub("", variant), threshold and threshold.replace(".", ","), again


def apply(suite):
    versions = NAMES["suites"][NAMES["same"].get(suite["id"], suite["id"])]
    legend = {}
    for r in suite["runs"]:
        base, threshold, again = split(r["variant"])
        code, text = versions[base]
        r["version"], r["daily"] = code, NAMES["tiers"]["models"][r["model"]]["daily"]
        r["code"] = code + (f" · {threshold}" if threshold else "") + (f" · pasada {again}" if again else "")
        legend.setdefault(code, text)
        for present, key in ((threshold, "threshold"), (again, "pass")):
            if present:
                legend.setdefault(*NAMES["suffixes"][key])
    suite["legend"] = sorted(legend.items(), key=lambda x: (x[0].startswith("·"), x[0]))
