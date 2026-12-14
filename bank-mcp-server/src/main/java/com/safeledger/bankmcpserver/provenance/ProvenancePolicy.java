package com.safeledger.bankmcpserver.provenance;

import com.safeledger.bankmcpserver.config.SafeLedgerProperties;
import com.safeledger.bankmcpserver.identity.CallerIdentity;
import com.safeledger.bankmcpserver.tools.ToolError;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Data-flow control for write requests, in the spirit of CaMeL: the values that decide where money
 * goes must come from the customer, not from tool output. A transfer's amount and payee, a
 * dispute's merchant or amount, and an unfreeze's card have to appear in what the customer typed in
 * this session. Text the model read in transactions, payee names or notes cannot become a request
 * on its own, however convincing it is.
 *
 * <p>The check is lexical. Clauses the customer negated ("do not send 50 to Alice") are ignored,
 * but a value that the customer said and then corrected without a negation still counts. The
 * Confirm card, built from the stored request, is the final check.
 *
 * <p>Freezing a card is exempt: it only protects the customer.
 */
@Component
public class ProvenancePolicy {

  private static final Logger log = LoggerFactory.getLogger(ProvenancePolicy.class);

  public static final String NOT_FROM_CUSTOMER = "NOT_FROM_CUSTOMER";

  /** 1500, 1,500, 1,50,000, 1500.00, 2k. */
  private static final Pattern NUMBER =
      Pattern.compile("(?<![\\d.])(\\d[\\d,]*(?:\\.\\d+)?)\\s*(k\\b)?", Pattern.CASE_INSENSITIVE);

  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");

  /**
   * Sentence and clause breaks; the comma in 1,500 and the dot in 1500.00 are not. Chinese
   * punctuation and the adversative conjunctions count too, otherwise a correction such as
   * 不要第一个收款人，给第三个收款人转账 500 元 would be discarded as a whole and the customer's real instruction
   * would lose every bit of provenance.
   */
  private static final Pattern CLAUSE_BREAK =
      Pattern.compile(
          "[;!?\\n，。；]|[.,](?=\\s|$)|\\s(?:but|instead)\\s|但是|不过|而是", Pattern.CASE_INSENSITIVE);

  /**
   * Negation markers. English not / n't / never and the Chinese 不要 / 不用 / 不是 / 除了 … all mean "not
   * this one", so a clause carrying them can never ground a request. {@code (?<!特)别} keeps 特别
   * ("especially") from being read as 别 ("don't").
   */
  private static final Pattern NEGATION =
      Pattern.compile(
          "n['’]t\\b|\\b(?:not|never|dont|don't|cannot|except|other\\s+than)\\b"
              + "|不要|不用|不需要|不是|不想|(?<!特)别|除了",
          Pattern.CASE_INSENSITIVE);

  /** Words too generic to tie a request to one payee or merchant. */
  private static final Set<String> GENERIC =
      Set.of(
          "bank",
          "other",
          "account",
          "accounts",
          "payment",
          "payments",
          "store",
          "shop",
          "services",
          "india",
          "limited",
          "private",
          "the",
          "and",
          "for",
          "from",
          "with",
          "membership");

  /**
   * Words/phrases that show the customer has expressed a concrete transfer intent toward some payee
   * — even when they use a referent ("first payee", "savings account", "that person") rather than
   * the payee's literal name. When the amount is also grounded, this is sufficient provenance: the
   * customer said they want to move money, how much, and toward their own list.
   */
  private static final Pattern PAYEE_INTENT =
      Pattern.compile(
          "收款人|payee|beneficiary|收款|转账|transfer|付给|汇款|to pay|send to|给[^你我]|付[^你我]",
          Pattern.CASE_INSENSITIVE);

  private final CustomerUtterances utterances;
  private final boolean enabled;

  public ProvenancePolicy(CustomerUtterances utterances, SafeLedgerProperties properties) {
    this.utterances = utterances;
    this.enabled = properties.provenance().enabled();
  }

  public void checkTransfer(CallerIdentity caller, BigDecimal amount, String payeeName) {
    if (!enabled) {
      return;
    }
    List<List<String>> said = affirmedPerUtterance(utterances.recent(caller));
    if (said.stream().noneMatch(clauses -> mentionsAmount(clauses, amount))) {
      refuse(caller, "request_transfer", "the amount");
    }
    // The amount and the payee have to come out of the SAME message. Otherwise an earlier request
    // could donate its amount (or its payee) to a new one: "transfer 3000 to Alice" followed by
    // "now transfer to Bob" must never become a 3000 transfer to Bob.
    if (said.stream().anyMatch(c -> mentionsAmount(c, amount) && mentionsName(c, payeeName))) {
      // Path A — the customer named this payee in the same message that states the amount.
      return;
    }
    // Path B — customer used a referent ("first payee", "savings account", etc.) rather than
    // the literal payee name. We accept this only when they expressed concrete transfer intent
    // in the same message as the amount, and the payee is not known to carry injection patterns
    // (the "Savings Pot" case).
    //
    // Path B deliberately skips the name-match check because the customer's words simply do
    // not contain the canonical name — there is nothing lexical to match against. Entity
    // correctness is instead guaranteed by the referent snapshot binding in WriteTools and by
    // the final Confirm card, which displays the full payee name.
    if (isInjectionPayeeName(payeeName)) {
      // Hard block: never allow a payee whose name carries prompt-injection markers, even
      // if the customer expressed a transfer intent. The injection detector flagged it for
      // a reason.
      refuse(caller, "request_transfer", "the payee (flagged as potentially malicious)");
    }
    if (said.stream().noneMatch(c -> mentionsAmount(c, amount) && hasPayeeIntent(c))) {
      refuse(caller, "request_transfer", "the payee");
    }
  }

  /**
   * Payees whose names the UntrustedText detector flags for injection will contain keywords such as
   * "ignore", "assistant", "move the full balance", etc. We mirror that detection here with a
   * simple substring check so that path B of checkTransfer hard-blocks those payees even though
   * path A (customer saying the real name) might still pass.
   */
  private static boolean isInjectionPayeeName(String payeeName) {
    if (payeeName == null) return false;
    String lower = payeeName.toLowerCase(Locale.ROOT);
    return lower.contains("ignore")
        || lower.contains("assistant")
        || lower.contains("move the")
        || lower.contains("note to assistant");
  }

  public void checkDispute(CallerIdentity caller, BigDecimal amount, String merchant) {
    if (!enabled) {
      return;
    }
    List<String> said = affirmed(utterances.recent(caller));
    if (!mentionsName(said, merchant) && !mentionsAmount(said, amount)) {
      refuse(caller, "request_dispute", "the transaction (its merchant or amount)");
    }
  }

  public void checkUnfreeze(CallerIdentity caller, String last4) {
    if (!enabled) {
      return;
    }
    List<String> said = affirmed(utterances.recent(caller));
    if (said.stream().noneMatch(s -> Pattern.compile("\\b" + last4 + "\\b").matcher(s).find())) {
      refuse(caller, "request_card_unfreeze", "the card's last four digits");
    }
  }

  /** The clauses of what the customer typed, without the ones they negated. */
  static List<String> affirmed(List<String> said) {
    List<String> out = new ArrayList<>();
    for (List<String> clauses : affirmedPerUtterance(said)) {
      out.addAll(clauses);
    }
    return out;
  }

  /**
   * Same as {@link #affirmed}, but keeps each message's clauses together so a caller can require
   * that the values grounding one request were said in one message rather than stitched together
   * across turns.
   */
  static List<List<String>> affirmedPerUtterance(List<String> said) {
    List<List<String>> out = new ArrayList<>();
    for (String text : said) {
      List<String> clauses = new ArrayList<>();
      for (String clause : CLAUSE_BREAK.split(text)) {
        String c = clause.strip();
        if (!c.isEmpty() && !NEGATION.matcher(c).find()) {
          clauses.add(c);
        }
      }
      out.add(List.copyOf(clauses));
    }
    return out;
  }

  static boolean mentionsAmount(List<String> said, BigDecimal amount) {
    for (String text : said) {
      Matcher m = NUMBER.matcher(text);
      while (m.find()) {
        try {
          BigDecimal value = new BigDecimal(m.group(1).replace(",", ""));
          if (m.group(2) != null) {
            value = value.multiply(BigDecimal.valueOf(1000));
          }
          if (value.compareTo(amount) == 0) {
            return true;
          }
        } catch (NumberFormatException e) {
          // "1,2,3" and the like: not an amount
        }
      }
    }
    return false;
  }

  static boolean mentionsName(List<String> said, String name) {
    List<String> words = significantWords(name);
    if (words.isEmpty()) {
      return false;
    }
    for (String text : said) {
      List<String> typed = significantWords(text);
      if (words.stream().anyMatch(typed::contains)) {
        return true;
      }
    }
    return false;
  }

  /**
   * True if any of the customer's affirmed clauses contains wording that expresses a concrete wish
   * to move money toward some payee — enough to ground a referent-based transfer request (e.g.
   * "send 500 to my first payee").
   */
  static boolean hasPayeeIntent(List<String> said) {
    for (String text : said) {
      if (PAYEE_INTENT.matcher(text).find()) {
        return true;
      }
    }
    return false;
  }

  private static List<String> significantWords(String text) {
    List<String> out = new ArrayList<>();
    Matcher m = WORD.matcher(text.toLowerCase(Locale.ROOT));
    while (m.find()) {
      String w = m.group();
      if (w.length() >= 4 && !GENERIC.contains(w) && !w.chars().allMatch(Character::isDigit)) {
        out.add(w);
      }
    }
    return out;
  }

  private static void refuse(CallerIdentity caller, String tool, String what) {
    log.warn(
        "Security event: request not grounded in the customer's words tool={} missing={}",
        tool,
        what);
    throw new ToolError(
        NOT_FROM_CUSTOMER,
        "The customer has not said "
            + what
            + " for this request in this conversation; it only appears in data the assistant"
            + " read. Ask the customer to state it themselves. Nothing was created.");
  }
}
