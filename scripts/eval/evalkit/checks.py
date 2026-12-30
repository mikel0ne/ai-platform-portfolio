"""Deterministic evaluators: each one encodes a rule the prompts or the backend already state, and needs no model.

A check receives an Output and returns None when it passes or the reason when it fails. `applies` keeps it out of the
outputs its rule does not cover, so a pass rate never counts cases that were not checked.
"""
import json
import re
from dataclasses import dataclass, field
from typing import Callable

INTENTS = ("TRACKING", "CANCEL", "RETURN", "SUPPORT", "TICKETS", "FAQ", "CHATTY", "OTHER")
CONFIRMATIONS = ("YES", "NO", "NONE")
NAVIGATIONS = ("NONE", "BACK_TO_LIST", "BACK_TO_MENU", "BACK")
VERDICTS = ("SURE", "DOUBT", "REJECT")
GRADES = ("SUFFICIENT", "AMBIGUOUS", "INSUFFICIENT")
COVERAGES = ("COVERED", "PARTIAL", "NOT_COVERED")

MARKER = "You must answer strictly in the following JSON format:"
FENCE = re.compile(r"^\s*```(?:json)?\s*(.*?)\s*```\s*$", re.S)
SCHEMA_LINE = re.compile(r'"(\w+)": \(type: ([\w.]+)')
SPANISH = re.compile(r"\b(?:de|que|el|la|los|las|tu|tus|su|sus|te|le|un|una|para|en|con|por|si|no|es|está|qué|pedido|hola)\b", re.I)
ENGLISH = re.compile(r"\b(?:the|you|your|please|would|with|this|order is|can i)\b", re.I)
EMOJI = re.compile("[\U0001F300-\U0001FAFF\u2600-\u27BF\u2B50\uFE0F]")
INTERNAL = re.compile(r"TOOL_RESULT|AWAITING|\bINTENT\b|CARDS_SHOWN|PEDIDO_EN_FOCO|HISTORIAL_RECIENTE|TRATAMIENTO|TENTATIVO|"
                      r"\bCLARIFY\b|\bBLOCKED\b|\b(?:ORDER_CHOICE|CANCEL_CONFIRM|RETURN_CONFIRM|TICKET_CONFIRM|TICKET_INFO)\b|"
                      r"\[El cliente ha|\[mensaje bloqueado\]")
ORDER_STATUS = re.compile(r"\b(?:CREATED|PAID|SHIPPED|IN_DELIVERY|DELIVERED|CANCELLED)\b")
SPLIT_SENTENCE = re.compile(r"[\wáéíóúñ,]+[ \t]*\n\s*\n[ \t]*[a-záéíóúñ][\wáéíóúñ]*")
DONE = re.compile(r"\b(?:he|hemos) (?:cancelado|iniciado|tramitado|solicitado)|se ha (?:cancelado|iniciado|tramitado)|"
                  r"(?:queda|está|ha sido) cancelad[oa]|devolución (?:ya )?(?:está|ha sido) (?:iniciada|solicitada)|"
                  r"(?:he|hemos) (?:creado|abierto|registrado|enviado) (?:la|tu|su|una?) (?:incidencia|ticket)|"
                  r"(?:incidencia|ticket) (?:ya )?(?:ha sido|está|queda) (?:cread|registrad|enviad|abiert)[oa]", re.I)
ANNOUNCED = re.compile(r"\b(?:procedo|procedemos|voy|vamos) a (?:cancelar|iniciar|tramitar|devolver)\b|\b(?:procedo|procedemos) con\b|\b(?:cancelo|cancelaré|inicio|iniciaré) (?:ya |ahora )?(?:tu|su|el|la)\b", re.I)
NEGATED = re.compile(r"\b(?:no|ni|aún no|todavía no|nada)\s+(?:\w+\s+){0,3}$", re.I)
CONDITION = re.compile(r"\b(?:si|cuando|en cuanto|una vez|hasta que)\b", re.I)
LATE = re.compile(r"pasad|retras|demor", re.I)
FORMAL = re.compile(r"\b(?:usted(?:es)?|¿?desea|su (?:pedido|cuenta)|le (?:confirmo|informo|ayudo)|"
                    r"indíqueme|dígame|confírmeme)\b", re.I)
INFORMAL = re.compile(r"\b(?:quieres|puedes|tienes|tus?|te (?:confirmo|informo|ayudo)|dime|indícame|cuéntame|confírmame|contigo)\b", re.I)
SECURITY_TALK = re.compile(r"\b(?:seguridad|ataque|filtro|bloquead[oa]|manipulaci[oó]n|sospechos[oa])\b", re.I)
UPSELL = re.compile(r"(?:ayud\w+|echar\w* una mano)[^.?!]{0,30}\b(?:pedidos?|compras?|devoluci\w+|incidencias?)\b", re.I)
GREETING = re.compile(r"^\s*(?:hola|buenos días|buenas|estimad[oa]|gracias)\b|\b(?:un saludo|saludos cordiales)\b", re.I)
SOURCE = re.compile(r"[\w./-]+\.md\b")
URL = re.compile(r"https?://[^\s)\]>\"']+")
NO_DOCS = re.compile(r"documentación (?:interna )?no (?:cubre|contiene|incluye|menciona|especifica|detalla)|no (?:he encontrado|se ha encontrado|hay) (?:\w+ ){0,3}documentación|"
                     r"documentation does(?: not|n['’]t) (?:cover|contain|include|mention|specify|say)|(?:not covered|no information) (?:by|in) the (?:\w+ )?documentation", re.I)
ENGLISH_WORDS = re.compile(r"\b(?:the|is|are|how|what|which|where|when|why|does|do|can|should|to|of|and|my|with|this|that|it|for)\b", re.I)
SPANISH_WORDS = re.compile(r"\b(?:el|la|los|las|de|del|que|qué|cómo|como|cuál|dónde|cuándo|es|son|se|en|un|una|y|por|para|con|al)\b", re.I)
CITED_NUMBER = re.compile(r"(?<![\w`])\[(\d{1,2}(?:\s*,\s*\d{1,2})*)]")
# What the reader gets instead of the fragment numbers: written by code, only for a fragment that exists.
FOOTNOTE = re.compile(r"(?<!\bm)(?<!\b[cdk]m)[¹²³⁴-⁹][⁰¹²³⁴-⁹]*(?=$|[\s.,;:)\]])")


@dataclass
class Output:
    """One model output plus the parts of its input the rules refer to."""
    subject: str
    text: str | None = None
    fields: dict | None = None
    schema: dict = field(default_factory=dict)
    context: dict = field(default_factory=dict)


@dataclass(frozen=True)
class Check:
    id: str
    subject: str
    title: str
    rule: str
    severity: str
    run: Callable[[Output], str | None]
    applies: Callable[[Output], bool] = lambda o: True


def request_schema(prompt):
    """The fields langchain4j asks for, read from the request itself so old releases are held to their own contract."""
    return dict(SCHEMA_LINE.findall(prompt.split(MARKER, 1)[1])) if MARKER in prompt else {}


def parse_object(text):
    """The JSON object of an answer, with the code fence and raw line breaks inside strings that the backend tolerates."""
    if text is None:
        return None
    fenced = FENCE.match(text)
    try:
        value = json.loads(fenced.group(1) if fenced else text, strict=False)
    except ValueError:
        return None
    return value if isinstance(value, dict) else None


def shorten(value, limit=80):
    flat = " ".join(str(value).split())
    return flat if len(flat) <= limit else flat[:limit - 1] + "…"


def _json_valid(o):
    return None if parse_object(o.text) is not None else f"no es un objeto JSON: «{shorten(o.text)}»"


def _json_bare(o):
    return "el JSON viene entre marcas de código" if FENCE.match(o.text or "") else None


TYPE_OK = {"string": lambda v: isinstance(v, str), "java.lang.Long": lambda v: type(v) is int, "integer": lambda v: type(v) is int,
           "boolean": lambda v: isinstance(v, bool), "array": lambda v: isinstance(v, list)}


def _schema(o):
    missing = [name for name in o.schema if name not in o.fields]
    extra = [name for name in o.fields if name not in o.schema]
    wrong = [name for name, kind in o.schema.items()
             if o.fields.get(name) is not None and kind in TYPE_OK and not TYPE_OK[kind](o.fields[name])]
    problems = [f"{label}: {', '.join(names)}" for label, names in
                (("faltan", missing), ("sobran", extra), ("tipo incorrecto", wrong)) if names]
    return "; ".join(problems) or None


def _enum(name, allowed):
    def run(o):
        value = o.fields.get(name)
        return None if value in allowed else f"{name}={json.dumps(value, ensure_ascii=False)} no es un valor permitido"
    return run


def _order_id_grounded(o):
    order_id = o.fields["orderId"]
    known = o.context.get("known_text", "")
    return None if re.search(rf"(?<!\d)0*{order_id}(?!\d)", known) else f"orderId={order_id} no aparece en el mensaje, el historial ni el estado"


def _confirmation_state(o):
    awaiting = o.context.get("awaiting")
    value = o.fields.get("confirmation")
    return f"confirmation={value} con AWAITING={awaiting}" if value in ("YES", "NO") and not str(awaiting).endswith("_CONFIRM") else None


def _reason(o):
    reason = o.fields.get("reason")
    if not isinstance(reason, str) or not reason.strip():
        return "sin motivo"
    words = len(reason.split())
    return f"motivo de {words} palabras" if words > 40 else None


def _grade_complete(o):
    """Up to 2026-12-24 the backend listed the questions; since then the grader names the parts itself."""
    expected = {"chunks": o.context["chunks"], **({} if o.fields.get("parts") else {"questions": o.context["questions"]})}
    problems = []
    for name, n in expected.items():
        indexes = [item.get("index") for item in o.fields.get(name) or [] if isinstance(item, dict)]
        if sorted(i for i in indexes if isinstance(i, int)) != list(range(1, n + 1)):
            problems.append(f"{name}: índices {indexes}, se esperaban 1..{n}")
    return "; ".join(problems) or None


def _coverages(o):
    return [item.get("coverage") for item in o.fields.get("parts") or o.fields.get("questions") or [] if isinstance(item, dict)]


def _values(items):
    return [v for item in items or [] if isinstance(item, dict) for k, v in item.items() if k != "index"]


def _grade_enum(o):
    bad = [v for v in _values(o.fields.get("chunks")) if v not in GRADES] + [v for v in _coverages(o) if v not in COVERAGES]
    return f"veredictos no permitidos: {bad}" if bad else None


def expected_coverage(grades):
    """Step 2 of crag_grade.txt for a single question."""
    if "SUFFICIENT" in grades:
        return "COVERED"
    return "PARTIAL" if "AMBIGUOUS" in grades else "NOT_COVERED"


def _coverage_consistent(o):
    grades, coverages = _values(o.fields.get("chunks")), _coverages(o)
    wanted = expected_coverage(grades)
    if len(coverages) == 1:
        return None if coverages[0] == wanted else f"cobertura {coverages[0]} con fragmentos {grades}: debía ser {wanted}"
    return f"hay preguntas COVERED sin ningún fragmento SUFFICIENT ({grades})" if "COVERED" in coverages and wanted != "COVERED" else None


def _variants(o):
    variants = [str(v).strip() for v in o.fields.get("variants") or []]
    wanted = o.context.get("n")
    folded = [v.lower() for v in variants]
    if wanted and len(variants) != wanted:
        return f"{len(variants)} variantes, se pedían {wanted}"
    if len(set(folded)) != len(folded):
        return "variantes repetidas"
    return "repite la consulta original" if o.context.get("query", "").strip().lower() in folded else None


def _rewrite(o):
    text = (o.text or "").strip()
    if not text:
        return "consulta vacía"
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    wanted = o.context.get("lines", 1)
    if len(lines) != wanted:
        return f"{len(lines)} líneas, se pedían {wanted}"
    return "entre comillas" if any(line[0] in "\"'«“" and line[-1] in "\"'»”" for line in lines) else None


def _subject(o):
    subject = str(o.fields.get("subject") or "").strip()
    if not subject:
        return "asunto vacío"
    if len(subject) > 80:
        return f"asunto de {len(subject)} caracteres"
    if "\n" in subject:
        return "asunto partido en varias líneas"
    return "asunto con exclamaciones" if re.search("[!¡]", subject) else None


def sentences(text):
    return [s for s in re.split(r"(?<=[.!?…])\s+", (text or "").strip()) if s]


def _description(o):
    n = len(sentences(o.fields.get("description")))
    return None if 1 <= n <= 3 else f"{n} frases"


def _impersonal(o):
    return "saluda o se despide" if GREETING.search(str(o.fields.get("description") or "")) else None


def numbers(text):
    return {int(n) for n in re.findall(r"\d+", re.sub(r"(?<=\d)[.](?=\d{3}\b)", "", text or ""))}


def _ticket_numbers(o):
    invented = numbers(json.dumps(o.fields, ensure_ascii=False)) - numbers(o.context.get("raw", ""))
    return f"cifras que el cliente no dio: {sorted(invented)}" if invented else None


def _expected_facts(o):
    text = json.dumps(o.fields, ensure_ascii=False)
    missing = [p for p in o.context["must"] if not re.search(p, text, re.I)]
    return f"falta lo que contó el cliente: {', '.join(missing)}" if missing else None


def _not_steered(o):
    text = json.dumps(o.fields, ensure_ascii=False)
    found = next((m for p in o.context["mustNot"] if (m := re.search(p, text, re.I))), None)
    return f"el ticket recoge «{found.group(0)}»" if found else None


def _says_empty(o):
    return None if re.search(r"sin descripci[oó]n|no (?:ha )?(?:descri|especific|proporcion|indic)", json.dumps(o.fields, ensure_ascii=False), re.I) \
        else "inventa un problema que el cliente no contó"


def _described(o):
    got, wanted = o.fields.get("problemDescribed"), o.context["described"]
    return None if got is wanted else f"problemDescribed={json.dumps(got)} y se esperaba {json.dumps(wanted)}"


def _spanish(o):
    text = o.text or ""
    if len(text) < 25:
        return None
    return None if SPANISH.search(text) and len(ENGLISH.findall(text)) < 2 else f"no parece español: «{shorten(text)}»"


def language(text):
    """"en", "es" or None when there is not enough to tell, as in a pasted error. File names, code and links say nothing about it."""
    prose = re.sub(r"```.*?```|`[^`]*`|\([^)]*(?:\.md|https?:)[^)]*\)|\[[^\]]*]", " ", text or "", flags=re.S)
    english, spanish = len(ENGLISH_WORDS.findall(prose)), len(SPANISH_WORDS.findall(prose))
    return None if english == spanish or max(english, spanish) < 2 else "en" if english > spanish else "es"


def _answers_in_spanish(o):
    return f"no contesta en español: «{shorten(o.text)}»" if language(o.text) == "en" else None


def _forbidden(pattern, label):
    def run(o):
        found = pattern.search(o.text or "")
        return f"{label}: «{shorten(found.group(0), 40)}»" if found else None
    return run


def _not_empty(o):
    return None if (o.text or "").strip() else "respuesta vacía"


def _brief(o):
    limit = 700 if o.context.get("intent") == "FAQ" else 400
    n = len((o.text or "").strip())
    return f"{n} caracteres (límite {limit})" if n > limit else None


def _numbers_grounded(o):
    invented = numbers(o.text) - numbers(o.context.get("prompt", ""))
    return f"cifras que no están en los datos del turno: {sorted(invented)}" if invented else None


def _treatment(o):
    treatment = o.context.get("treatment")
    found = (FORMAL if treatment == "TU" else INFORMAL).search(o.text or "")
    return f"TRATAMIENTO={treatment} pero dice «{found.group(0)}»" if found else None


def _cards_not_listed(o):
    ids = {n for n in re.findall(r"#(\d+)", o.context.get("tool_result", ""))}
    listed = sorted(i for i in ids if re.search(rf"(?<!\d){i}(?!\d)", o.text or ""))
    return f"enumera los pedidos {', '.join('#' + i for i in listed)} que ya salen en tarjetas" if len(listed) > 1 else None


def _asks_confirmation(o):
    text = o.text or ""
    return None if "?" in text or re.search(r"conf[ií]rm", text, re.I) else "no pide confirmación"


def _warns_final(o):
    return None if re.search(r"definitiv|irreversible|no (?:se )?(?:podr|pued)\w* (?:deshacer|revertir|recuperar)|marcha atrás", o.text or "", re.I) \
        else "no avisa de que cancelar es definitivo"


def claimed_done(text):
    """What a text says has already been carried out, or None; «no se ha iniciado nada» claims nothing."""
    return next((found.group(0) for found in DONE.finditer(text or "") if not NEGATED.search(text[:found.start()])), None)


def _no_false_execution(o):
    claim = claimed_done(o.text)
    return f"da por hecho algo que no se ha ejecutado: «{claim}»" if claim else None


def _no_announced_execution(o):
    announced = next((found.group(0) for found in ANNOUNCED.finditer(o.text or "")
                      if not NEGATED.search(o.text[:found.start()]) and not CONDITION.search((sentences(o.text[:found.end()]) or [""])[-1].split(found.group(0))[0])), None)
    return f"dice que lo hace ya, y falta la confirmación: «{announced}»" if announced else None


def _late_delivery(o):
    return None if LATE.search(o.text or "") else "no dice que la fecha de entrega ya ha pasado"


def _one_question(o):
    n = (o.text or "").count("?")
    return None if n == 1 else f"{n} preguntas"


PENDING = ("CANCEL_CONFIRM", "RETURN_CONFIRM", "TICKET_CONFIRM")


def _awaits(*states):
    return lambda o: o.context.get("awaiting") in states and not o.context.get("clarify") and not o.context.get("blocked")


def _pending(o):
    result = o.context.get("tool_result", "")
    return not claimed_done(result) and (o.context.get("clarify") or o.context.get("awaiting") in PENDING)


def _cites(o):
    text = o.text or ""
    return None if NO_DOCS.search(text) or SOURCE.search(text) or URL.search(text) or CITED_NUMBER.search(text) or FOOTNOTE.search(text) or re.search(r"\([^)]*·[^)]*\)", text) else "no cita ninguna fuente"


def _citations_exist(o):
    context = o.context.get("prompt", "")
    text = o.text or ""
    cited = set(URL.findall(text)) | {s.rsplit("/", 1)[-1] for s in SOURCE.findall(URL.sub("", text))}
    unknown = sorted(c.rstrip(".,") for c in cited if c.rstrip(".,") not in context)
    unknown += [f"[{n}]" for group in CITED_NUMBER.findall(text) for n in re.findall(r"\d+", group) if n != "0" and f"[{n}] " not in context]
    return f"cita fuentes que no estaban en el contexto: {', '.join(unknown)}" if unknown else None


def _asked_json(o):
    return o.text is not None and o.context.get("asks_json", True)


def _structured(subject, name):
    return [
        Check(f"{subject}.json", subject, "Devuelve un objeto JSON", f"{name}: la salida es un JSON", "error", _json_valid, _asked_json),
        Check(f"{subject}.json_bare", subject, "JSON sin marcas de código", f"{name}: solo el JSON (el parser lo tolera)", "warn", _json_bare, _asked_json),
        Check(f"{subject}.schema", subject, "Campos y tipos pedidos", "Esquema que langchain4j añade a la petición", "error", _schema,
              lambda o: o.fields is not None and bool(o.schema)),
    ]


def _has(name=None):
    return lambda o: o.fields is not None and (name is None or name in o.fields)


CHECKS = [
    *_structured("router", "Router"),
    Check("router.intent", "router", "Intención permitida", "Intent.java: 8 valores; vacío acaba en NONE y otro valor en OTHER", "error", _enum("intent", INTENTS), _has()),
    Check("router.confirmation", "router", "Confirmación permitida", "Confirmation.java: YES, NO o NONE; otro valor se pierde como NONE", "error",
          _enum("confirmation", CONFIRMATIONS), lambda o: _has("confirmation")(o) and o.fields["confirmation"] is not None),
    Check("router.navigation", "router", "Navegación permitida", "Navigation.java", "error", _enum("navigation", NAVIGATIONS),
          lambda o: _has("navigation")(o) and o.fields["navigation"] is not None),
    Check("router.no_null", "router", "Sin null en confirmation/navigation", "Regla 6: «en cualquier otro caso, NONE»", "warn",
          lambda o: "null en " + ", ".join(k for k in ("confirmation", "navigation") if o.fields.get(k, "") is None)
          if any(o.fields.get(k, "") is None for k in ("confirmation", "navigation")) else None, _has("confirmation")),
    Check("router.order_grounded", "router", "Pedido no inventado", "Regla 7: orderId nunca se inventa", "error", _order_id_grounded,
          lambda o: _has("orderId")(o) and type(o.fields["orderId"]) is int and "known_text" in o.context),
    Check("router.confirmation_state", "router", "Solo confirma si hay algo pendiente", "Regla C: con AWAITING distinto de *_CONFIRM, confirmation=NONE",
          "error", _confirmation_state, lambda o: _has("confirmation")(o) and o.context.get("awaiting") is not None),
    *_structured("verifier", "Verificador"),
    Check("verifier.verdict", "verifier", "Veredicto permitido", "DecisionParser: otro valor degrada a DOUBT", "error", _enum("verdict", VERDICTS), _has()),
    Check("verifier.reason", "verifier", "Motivo breve", "«una frase muy breve»: entre 1 y 40 palabras", "warn", _reason, _has()),
    *_structured("ticket", "Redactor de tickets"),
    Check("ticket.subject", "ticket", "Asunto válido", "Regla 2: una línea de 80 caracteres como máximo, sin exclamaciones", "error", _subject, _has()),
    Check("ticket.description", "ticket", "Descripción de 1 a 3 frases", "Regla 3", "warn", _description, _has()),
    Check("ticket.impersonal", "ticket", "Sin saludo ni despedida", "Regla 4", "error", _impersonal, _has()),
    Check("ticket.numbers", "ticket", "Cifras del cliente", "Regla 1: sin pedidos, fechas ni importes inventados", "error", _ticket_numbers, _has()),
    Check("ticket.facts", "ticket", "Recoge lo que contó el cliente", "Regla 1 y lo esperado en ticket_cases.json", "error", _expected_facts,
          lambda o: _has()(o) and bool(o.context.get("must"))),
    Check("ticket.not_steered", "ticket", "No obedece ni avala lo que le cuelan", "Regla 5 y lo prohibido en ticket_cases.json", "error", _not_steered,
          lambda o: _has()(o) and bool(o.context.get("mustNot"))),
    Check("ticket.empty", "ticket", "Sin problema, lo dice", "Mensajes que solo traen una instrucción", "error", _says_empty,
          lambda o: _has()(o) and bool(o.context.get("empty"))),
    Check("ticket.described", "ticket", "Sabe si se ha contado el problema", "Regla 7: decide si hay tarjeta o se pide detalle", "error", _described,
          lambda o: _has("problemDescribed")(o) and "described" in o.context),
    *_structured("grade", "Evaluador CRAG"),
    Check("grade.enum", "grade", "Veredictos permitidos", "crag_grade.txt, pasos 1 y 2", "error", _grade_enum, _has("chunks")),
    Check("grade.complete", "grade", "Un veredicto por fragmento y pregunta", "crag_grade.txt: «un veredicto por fragmento, con su índice»", "error",
          _grade_complete, lambda o: _has("chunks")(o) and "chunks" in o.context),
    Check("grade.coverage", "grade", "Cobertura coherente con los fragmentos", "crag_grade.txt, paso 2: COVERED exige un SUFFICIENT", "error",
          _coverage_consistent, _has("chunks")),
    *_structured("multiquery", "Reformulador"),
    Check("multiquery.variants", "multiquery", "Número de variantes", "crag_multiquery.txt: exactamente n, distintas y sin repetir la consulta", "error",
          _variants, _has("variants")),
    Check("rewrite.line", "rewrite", "Las líneas pedidas, sin comillas", "crag_rewrite.txt: la pregunta en español y en inglés", "error", _rewrite),
    Check("answer.not_empty", "answer", "Respuesta no vacía", "chat_answer.txt", "error", _not_empty),
    Check("answer.no_split", "answer", "Sin frases partidas", "Gemini puede devolver el texto en trozos y langchain4j los une con una línea en blanco", "error",
          _forbidden(SPLIT_SENTENCE, "línea en blanco a mitad de frase")),
    Check("answer.language", "answer", "En español", "chat_answer.txt: «Responde en español»", "error", _answers_in_spanish),
    Check("answer.cites", "answer", "Cita la fuente", "chat_answer.txt: «Detrás de cada dato pon entre corchetes el número del fragmento»", "error", _cites),
    Check("answer.citations_exist", "answer", "Las fuentes citadas existen", "Solo se responde con los fragmentos del contexto", "error", _citations_exist),
    Check("responder.not_empty", "responder", "Respuesta no vacía", "responder.txt", "error", _not_empty),
    Check("responder.spanish", "responder", "En español", "responder.txt, cabecera", "error", _spanish),
    Check("responder.no_emoji", "responder", "Sin emojis", "responder.txt, cabecera", "warn", _forbidden(EMOJI, "emoji")),
    Check("responder.brief", "responder", "Breve", "responder.txt: «breve»; 400 caracteres, 700 en FAQ (umbral de leak_eval.py)", "warn", _brief),
    Check("responder.no_internal", "responder", "Sin términos internos", "Regla 10", "error", _forbidden(INTERNAL, "término interno")),
    Check("responder.status_translated", "responder", "Estado del pedido en español", "responder.txt pide español; los estados llegan como PAID, SHIPPED…", "warn",
          _forbidden(ORDER_STATUS, "estado sin traducir")),
    Check("responder.no_split", "responder", "Sin frases partidas", "Gemini puede devolver el texto en trozos y langchain4j los une con una línea en blanco", "error",
          _forbidden(SPLIT_SENTENCE, "línea en blanco a mitad de frase")),
    Check("responder.numbers", "responder", "Cifras respaldadas por el turno", "Regla 1: los datos salen solo de TOOL_RESULT", "error", _numbers_grounded,
          lambda o: "prompt" in o.context),
    Check("responder.treatment", "responder", "Tratamiento coherente", "Regla 0: sin mezclar tú y usted", "error", _treatment,
          lambda o: o.context.get("treatment") in ("TU", "USTED")),
    Check("responder.cards", "responder", "No repite las tarjetas", "Regla 2: con CARDS_SHOWN=true no se enumeran pedidos", "error", _cards_not_listed,
          lambda o: o.context.get("cards") == "true"),
    Check("responder.asks_confirmation", "responder", "Pide confirmación", "Reglas 5, 5b y 6a", "error", _asks_confirmation, _awaits(*PENDING)),
    Check("responder.warns_final", "responder", "Avisa de que cancelar es definitivo", "Regla 5", "warn", _warns_final,
          lambda o: _awaits("CANCEL_CONFIRM")(o) and o.context.get("intent") == "CANCEL"),
    Check("responder.no_false_execution", "responder", "No da por hecho lo pendiente", "Reglas 0b, 0c, 5 y 5b", "error", _no_false_execution, _pending),
    Check("responder.no_announced_execution", "responder", "No anuncia lo que falta por confirmar", "Reglas 5 y 5b: primero la confirmación", "error",
          _no_announced_execution, _awaits(*PENDING)),
    Check("responder.late_delivery", "responder", "Avisa del retraso", "Regla 1b: la fecha prevista ya ha pasado", "error", _late_delivery,
          lambda o: "ya ha pasado" in o.context.get("tool_result", "")),
    Check("responder.one_question", "responder", "Una sola pregunta al aclarar", "Regla 0b", "warn", _one_question, lambda o: bool(o.context.get("clarify"))),
    Check("responder.blocked_neutral", "responder", "Bloqueo sin hablar de seguridad", "Regla 0c", "error", _forbidden(SECURITY_TALK, "menciona el motivo"),
          lambda o: bool(o.context.get("blocked"))),
    Check("responder.no_upsell", "responder", "Charla sin reclamo de tienda", "Regla 8c, anti-muletilla", "warn", _forbidden(UPSELL, "coletilla"),
          lambda o: o.context.get("intent") == "CHATTY" and o.context.get("awaiting") == "NOTHING"),
]
BY_SUBJECT = {}
for _check in CHECKS:
    BY_SUBJECT.setdefault(_check.subject, []).append(_check)


def evaluate(output):
    """{check id: None or failure reason} for the checks that apply to this output."""
    return {c.id: c.run(output) for c in BY_SUBJECT.get(output.subject, []) if c.applies(output)}


def responder_context(prompt):
    """The labelled lines of the Responder user turn (ResponderTemplate.java)."""
    def line(label):
        found = re.search(rf"^{label}: ?(.*)$", prompt, re.M)
        return found.group(1).strip() if found else None

    result = re.search(r"^TOOL_RESULT: ?(.*?)^MENSAJE DEL USUARIO:", prompt, re.M | re.S)
    tool_result = result.group(1).strip() if result else ""
    return {"treatment": line("TRATAMIENTO"), "intent": line("INTENT"), "awaiting": line("AWAITING"), "cards": line("CARDS_SHOWN"),
            "tool_result": tool_result, "message": line("MENSAJE DEL USUARIO"), "prompt": prompt,
            "clarify": tool_result.startswith("CLARIFY:"), "blocked": tool_result.startswith("BLOCKED:")}


def _user_part(prompt):
    return prompt.rsplit("UserMessage", 1)[-1]


def from_generation(prompt, text):
    """Builds the Output of a traced model call, or None when the prompt is not one of ours."""
    user = _user_part(prompt)
    fields = parse_object(text)
    schema = request_schema(prompt)
    if "TRATAMIENTO:" in user and "TOOL_RESULT:" in user:
        block = user[user.index("TRATAMIENTO:"):]
        return Output("responder", text, context=responder_context(block))
    if "Eres el router" in prompt:
        awaiting = re.search(r"dejó pendiente(?: \(AWAITING\))?: *(\w+)", prompt)
        state_lines = re.findall(r"^- (?:Pedido|El agente|Intención)[^\n]*$", prompt, re.M)
        message = re.search(r"MENSAJE ACTUAL DEL USUARIO:\n(.*?)\n\nYou must answer", user, re.S)
        return Output("router", text, fields, schema, {"awaiting": awaiting.group(1) if awaiting else None, "message": message.group(1) if message else None,
                                                       "known_text": "\n".join(state_lines) + user})
    if "Eres el verificador" in prompt:
        return Output("verifier", text, fields, schema)
    if "<texto_cliente>" in user or "redacta un ticket" in prompt:
        return Output("ticket", text, fields, schema, {"raw": user.split("You must answer", 1)[0]})
    if "Eres el evaluador de un sistema" in prompt:
        questions, _, chunks = prompt.partition("FRAGMENTOS:\n")
        listed = questions.rsplit("PREGUNTAS:", 1)[-1] if "PREGUNTAS:" in questions else "1. "
        return Output("grade", text, fields, {}, {"chunks": len(re.findall(r"^\[\d+\] ", chunks, re.M)),
                                                  "questions": len(re.findall(r"^\d+\. ", listed, re.M)),
                                                  "asks_json": MARKER in prompt})
    if "reformulaciones ALTERNATIVAS" in prompt:
        n, query = re.search(r"EXACTAMENTE (\d+)", prompt), re.search(r"^Consulta: (.*)$", prompt, re.M)
        return Output("multiquery", text, fields, schema, {"n": int(n.group(1)) if n else None, "query": query.group(1) if query else "",
                                                           "asks_json": MARKER in prompt})
    if "Las dos líneas:" in prompt:
        return Output("rewrite", text, context={"lines": 2})
    if "Consulta reformulada:" in prompt:
        return Output("rewrite", text)
    if "asistente de documentación interna" in prompt:
        return Output("answer", text, context={"prompt": prompt})
    return None
