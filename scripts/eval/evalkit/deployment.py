"""What really runs in the cluster: application.yml with the variables of the deployed values file on top, as Spring resolves them."""
import re

import decision_eval as de

APPS = {"l1": (de.L1 / "src/main/resources/application.yml", de.ROOT / "infra/values-l1-copilot-backend.yaml"),
        "autoops": (de.AUTOOPS / "backend/src/main/resources/application.yml", de.ROOT / "infra/values-autoops-backend.yaml")}


def pinned(model):
    """A model behind an alias can change without a commit, so no saved measurement speaks for it."""
    if model.endswith("-latest"):
        raise ValueError(f"{model} is an alias: deploy a fixed version, or its measurements prove nothing")
    return model


def scalars(text):
    """{dotted.key: value} of the plain values of a YAML file; lists and block texts are not configuration this report reads."""
    out, path = {}, []
    for line in text.splitlines():
        found = re.match(r"^( *)([\w.-]+):(?: +(.*))?$", line.split(" #")[0].rstrip())
        if not found:
            continue
        indent, key, value = len(found[1]), found[2], (found[3] or "").strip()
        path = [(i, k) for i, k in path if i < indent] + [(indent, key)]
        if value:
            out[".".join(k for _, k in path)] = value.strip("\"'")
    return out


def environment_names(key):
    """The two spellings Spring accepts: a dash either disappears or becomes an underscore."""
    return [key.replace("-", dash).replace(".", "_").upper() for dash in ("", "_")]


def effective(app_text, values_text):
    """A lookup of the value each key has in the cluster."""
    base, variables = scalars(app_text), {k.removeprefix("configmap.data."): v for k, v in scalars(values_text).items() if k.startswith("configmap.data.")}

    def value(key):
        raw = next((variables[n] for n in environment_names(key) if n in variables), base.get(key))
        if raw is None:
            raise ValueError(f"{key} is neither in application.yml nor in the values file")
        reference = re.fullmatch(r"\$\{(\w+):?(.*)\}", raw)
        return variables.get(reference[1], reference[2]) if reference else raw
    return value


def read(app):
    return effective(*(path.read_text(encoding="utf-8") for path in APPS[app]))


def config(l1=None, autoops=None):
    """The models, prompts and thresholds the report calls deployed."""
    l1, autoops = l1 or read("l1"), autoops or read("autoops")

    def fallback(block):
        return pinned(l1(f"{block}.model")) if l1(f"{block}.enabled") == "true" else None

    def verifier_fallback():
        spare = fallback("copilot.verifier.fallback")
        backend = l1("copilot.verifier.fallback.backend") if spare else None
        return pinned(backend) if backend and backend != "gemini" else spare
    return {"router_model": pinned(l1("langchain4j.gemini.model-name")), "llm_fallback": fallback("copilot.llm-fallback"),
            "autoops_model": pinned(autoops("autoops.llm.chat-model-name")), "multi_query": int(autoops("autoops.crag.multi-query-n")) > 1, "embedding_model": pinned(autoops("autoops.llm.embedding-model-name")),
            "safety_model": pinned(l1("copilot.safety-judge.backend")), "safety_prompt": l1("copilot.safety-judge.prompt"), "safety_threshold": float(l1("copilot.safety-judge.threshold")),
            "safety_fallback": fallback("copilot.safety-judge.fallback"),
            "verifier_model": pinned(l1("copilot.verifier.backend")), "verifier_threshold": float(l1("copilot.verifier.sure-threshold")), "verifier_fallback": verifier_fallback()}
