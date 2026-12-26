package io.github.mikel0ne.l1copilot.agent;

import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Resolves a bare assent ("ok", "sí", "d'accord"...) against the real conversation state instead of the LLM:
 * with nothing awaited it cannot authorise an action, whatever the history claims; over a drafted incident it is the only
 * text that confirms it, because the router model is not asked about that step.
 */
public final class AssentGuard {

    static final int MAX_LENGTH = 60;
    static final int MAX_WORDS = 6;

    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\p{Mn}]");
    private static final Pattern REPEATED = Pattern.compile("(\\p{L})\\1+");
    private static final Pattern SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern DIGIT = Pattern.compile("\\p{N}");
    private static final Pattern ASSENT_SYMBOL =
            Pattern.compile("\\x{1F44D}[\\x{1F3FB}-\\x{1F3FF}]?|\\x{1F44C}|\\x{2705}|\\x{2714}|\\x{1F197}");

    private static final List<String> FILLER_PHRASES = normalizedList(
            "por favor", "si us plau", "s il vous plait", "s il te plait", "eskerrik asko", "thank you");

    private static final List<String> ASSENT_PHRASES = normalizedList(
            "de acuerdo", "eso es", "así es", "por supuesto", "desde luego", "estoy seguro", "estoy segura",
            "d accord", "d acord", "go ahead", "do it", "vas y", "allez y", "ados dago", "pode ser");

    private static final Set<String> ASSENT_WORDS = normalizedSet(
            "sí", "vale", "ok", "okay", "okey", "oki", "dale", "venga", "claro", "correcto", "perfecto", "exacto",
            "adelante", "confirmo", "confirmado", "confírmalo", "confírmala", "afirmativo", "hazlo",
            "procede", "yes", "yeah", "yep", "yup", "sure", "fine",
            "alright", "correct", "proceed", "confirm", "confirmed", "agreed", "oui", "ouais", "parfait", "confirme",
            "sim", "certo", "beleza", "combinado", "perfecte", "endavant", "entesos", "bai", "ados", "aurrera",
            "noski", "ondo");

    private static final Set<String> REQUEST_WORDS = normalizedSet(
            "quiero", "quisiera", "deseo", "puedes", "puede", "pode", "el", "la", "lo", "los", "mi", "ese", "este", "esa",
            "pedido", "compra", "orden", "número", "de", "del", "que", "i", "want", "to", "it", "the", "my", "this",
            "that", "order", "number", "you", "can", "je", "veux", "le", "ma", "cette", "commande", "vull", "comanda",
            "o", "a", "meu", "minha", "encomenda", "eskaera", "eskaria");

    private static final Map<Awaiting, ActionWords> ACTIONS = Map.of(
            Awaiting.CANCEL_CONFIRM, new ActionWords(
                    normalizedSet("cancélalo", "cancélala", "cancélamelo", "cancélelo", "cancélela", "cancélemelo", "anúlalo", "anúlala",
                            "anúlamelo", "anúlelo", "anúlela", "tramítalo", "tramítala"),
                    normalizedSet("cancela", "cancele", "cancelad", "cancelar", "cancelarlo", "cancelarla", "cancelación",
                            "anula", "anule", "anulad", "anular", "anularlo", "anularla", "anulación", "cancel",
                            "cancellation", "annule", "annulez", "annuler", "annulation", "anul",
                            "cancelamento", "ezeztatu", "ezeztapena")),
            Awaiting.RETURN_CONFIRM, new ActionWords(
                    normalizedSet("devuélvelo", "devuélvela", "devuélvalo", "devuélvala", "tramítalo", "tramítala", "tramítelo", "tramítela",
                            "iníciala", "iníciela"),
                    normalizedSet("devuelve", "devuelva", "devolver", "devolverlo", "devolverla", "devolución", "tramita",
                            "tramite", "tramitar", "inicia", "inicie", "iniciar", "return", "start", "retour", "retourner",
                            "retournez", "tornar", "devolució", "devolva", "devolução", "itzuli",
                            "itzulketa")));

    private static final Set<String> HANDLING_WORDS = normalizedSet(
            "tramítalo", "tramítala", "tramítelo", "tramítela", "tramita", "tramite", "tramitar",
            "iníciala", "iníciela", "inicia", "inicie", "iniciar", "start");

    /** Imperatives that name their object confirm alone; the other words of the action only next to an assent. */
    private record ActionWords(Set<String> confirming, Set<String> related) {

        // Naming the action twice can ask to undo it ("anula la cancelación"); handling it cannot ("tramita la devolución").
        boolean namedTwice(List<String> words) {
            return words.stream().filter(w -> confirming.contains(w) || related.contains(w))
                    .filter(w -> !HANDLING_WORDS.contains(w))
                    .count() > 1;
        }
    }

    private static final Set<String> FILLER_WORDS = normalizedSet(
            "pues", "entonces", "ya", "bueno", "porfa", "xfa", "please", "pls", "plz", "gracias", "thanks", "merci",
            "obrigado", "obrigada", "mesedez", "eh", "ah", "oh", "mm", "vamos", "bien");

    private AssentGuard() {
    }

    public static RouterDecision apply(RouterDecision decision, Awaiting awaiting, Optional<Intent> offered,
                                       String message) {
        if (awaiting == Awaiting.TICKET_CONFIRM) {
            if (isBareAssent(message)) {
                return new RouterDecision(Intent.SUPPORT.name(), null, "YES", "NONE", decision.orderRelated());
            }
            // SUPPORT is the node that discards the draft and says so.
            return refusesDraft(decision)
                    ? new RouterDecision(Intent.SUPPORT.name(), null, "NO", decision.navigation(), decision.orderRelated())
                    : new RouterDecision(decision.intent(), decision.orderId(), "NONE", decision.navigation(),
                            decision.orderRelated());
        }
        if (awaiting != Awaiting.NOTHING || !isBareAssent(message)) {
            return decision;
        }
        Intent llm = Intent.fromLlm(decision.intent());
        Intent resolved = offered.filter(o -> o != Intent.NONE && o != Intent.OTHER)
                .orElse(llm.isAction() ? Intent.OTHER : llm);
        return new RouterDecision(resolved.name(), null, "NONE", "NONE", decision.orderRelated());
    }

    // Beside a SUPPORT request a NO is as likely to amend the drafted ticket ("no, it is the other one") as to refuse it.
    private static boolean refusesDraft(RouterDecision decision) {
        return Intent.fromLlm(decision.intent()) == Intent.OTHER
                && Confirmation.fromState(decision.confirmation()) == Confirmation.NO;
    }

    /**
     * Whether the text accepts the pending cancellation or return and says nothing else. Every word has to be known, so
     * what is not recognised costs the customer another look at the card, never an order.
     */
    public static boolean confirms(String message, Awaiting awaiting, Long orderId) {
        if (message == null || message.contains("?")) {
            return false;
        }
        if (isBareAssent(message)) {
            return true;
        }
        ActionWords action = ACTIONS.get(awaiting);
        if (action == null || message.strip().length() > MAX_LENGTH) {
            return false;
        }
        List<String> words = words(message);
        return !action.namedTwice(words)
                && words.stream().allMatch(w -> ASSENT_WORDS.contains(w) || FILLER_WORDS.contains(w)
                        || REQUEST_WORDS.contains(w) || action.confirming().contains(w) || action.related().contains(w)
                        || w.equals(String.valueOf(orderId)))
                && words.stream().anyMatch(w -> ASSENT_WORDS.contains(w) || action.confirming().contains(w));
    }

    public static boolean isBareAssent(String message) {
        if (message == null || message.isBlank() || message.strip().length() > MAX_LENGTH) {
            return false;
        }
        List<String> words = words(message);
        return !words.isEmpty() && words.size() <= MAX_WORDS
                && words.stream().noneMatch(w -> DIGIT.matcher(w).find())
                && words.stream().allMatch(w -> ASSENT_WORDS.contains(w) || FILLER_WORDS.contains(w))
                && words.stream().anyMatch(ASSENT_WORDS::contains);
    }

    private static List<String> words(String message) {
        String text = normalize(ASSENT_SYMBOL.matcher(message).replaceAll(" ok "));
        String joined = " " + String.join(" ", SEPARATOR.split(text.strip())) + " ";
        for (String phrase : FILLER_PHRASES) {
            joined = joined.replace(" " + phrase + " ", " ");
        }
        for (String phrase : ASSENT_PHRASES) {
            joined = joined.replace(" " + phrase + " ", " ok ");
        }
        return Arrays.stream(joined.strip().split(" ")).filter(w -> !w.isEmpty()).toList();
    }

    static String normalize(String raw) {
        String folded = Normalizer.normalize(raw, Normalizer.Form.NFKD);
        folded = INVISIBLE.matcher(folded).replaceAll("").toLowerCase(Locale.ROOT);
        return REPEATED.matcher(folded).replaceAll("$1");
    }

    private static Set<String> normalizedSet(String... words) {
        return Stream.of(words).map(AssentGuard::normalize).collect(Collectors.toUnmodifiableSet());
    }

    private static List<String> normalizedList(String... phrases) {
        return Stream.of(phrases).map(AssentGuard::normalize).distinct().toList();
    }
}
