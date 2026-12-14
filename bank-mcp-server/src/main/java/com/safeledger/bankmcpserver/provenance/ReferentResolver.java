package com.safeledger.bankmcpserver.provenance;

import com.safeledger.bankmcpserver.identity.CallerIdentity;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Resolves referential expressions (\"first payee\", \"第二个收款人\", \"last payee\", \"2nd payee\")
 * into a 0-based index against the ordered snapshot the customer was shown. Runs over the
 * customer's original utterances — what the customer actually typed, not what the model said.
 *
 * <p>This is a backend-side resolution. The index never comes from the LLM; the LLM provides only
 * the target payeeId, which we independently verify against the index we derived from customer
 * speech plus the latest ToolSnapshot.
 */
@Component
public class ReferentResolver {

  private static final Logger log = LoggerFactory.getLogger(ReferentResolver.class);

  /** 一、二、三、四、五、六、七、八、九、十 */
  private static final String CN_DIGIT = "[零一二三四五六七八九十两]";

  /**
   * Payee intent words, same set ProvenancePolicy uses — but here we also need the referent index
   * that appears near these words.
   */
  private static final Pattern PAYEE_NEARBY =
      Pattern.compile(
          "收款人|payee|beneficiary|转账|transfer|付给|send to|to pay", Pattern.CASE_INSENSITIVE);

  /** 第一个 / 第二个 / ... —— Chinese */
  private static final Pattern CN_ORDINAL =
      Pattern.compile("第\\s*(?<ord>" + CN_DIGIT + "+|\\d+)\\s*[个位名笔]*");

  /** first payee / second one / 3rd payee / last payee —— English */
  private static final Pattern EN_ORDINAL =
      Pattern.compile(
          "(?<ord>first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|last|\\d+(?:st|nd|rd|th))",
          Pattern.CASE_INSENSITIVE);

  /** Does the clause mention a payee-relevant word right next to or near the ordinal? */
  private static final Pattern NEAR_PAYEE =
      Pattern.compile("(收款人|payee|beneficiary|对方|人|recipient)", Pattern.CASE_INSENSITIVE);

  /** Clause separators, including the Chinese comma and the adversative conjunctions. */
  private static final Pattern CLAUSE_SPLIT =
      Pattern.compile("[;!?\\n,，。；]|\\s(?:but|instead|rather)\\s|但是|不过|但|而是");

  /**
   * Negation markers on a single clause. Chinese 不要/不是/别/不用/除了 mean "not that one"; English not /
   * n't / never / except / other than mean the same. A negated clause must never be used to pick a
   * payee.
   */
  private static final Pattern NEGATION =
      Pattern.compile(
          "不要|不是|不用|不需要|除了|别|n['’]t\\b|\\b(?:not|never|dont|don't|cannot|except|other\\s+than)\\b",
          Pattern.CASE_INSENSITIVE);

  /** One ordinal mention found in a single utterance, with the clause it sits in. */
  private record Candidate(int index, String referentText, String clause, boolean negated) {}

  public enum Kind {
    /** Customer used a referent we resolved to an index. */
    REFERENT_INDEX,
    /** Customer said a payee name directly (lexical match). */
    DIRECT_NAME,
    /** Couldn't resolve either — needs further handling. */
    UNRESOLVED
  }

  public record ReferentResult(
      Kind kind,
      Integer index, // 0-based, only when kind == REFERENT_INDEX
      String referentText, // the raw substring that matched, e.g. "第一个收款人"
      String matchedClause, // full clause the referent appeared in
      boolean hasPayeeIntent) {}

  private final CustomerUtterances utterances;

  public ReferentResolver(CustomerUtterances utterances) {
    this.utterances = utterances;
  }

  public ReferentResult resolvePayeeReferent(CallerIdentity caller) {
    // recent() returns newest-first. Negation filtering happens per clause below (Chinese and
    // English), which is stricter than ProvenancePolicy.affirmed(): that splitter does not break on
    // the Chinese comma, so "不要第一个，给第三个" would be dropped wholesale instead of resolving
    // to the third payee.
    return resolvePayeeReferent(utterances.recent(caller));
  }

  /**
   * Package-visible for unit tests.
   *
   * <p>Resolution rules (newest instruction wins, negations never select):
   *
   * <ul>
   *   <li>"给第三个收款人转账" → index 2
   *   <li>"不要第一个，给第三个" → index 2 (the negated clause is dropped, the affirmative one wins)
   *   <li>"不要第一个" → UNRESOLVED (all mentions negated — must not auto-select)
   *   <li>a single utterance naming two different indices → UNRESOLVED (ambiguous, ask the
   *       customer)
   * </ul>
   */
  ReferentResult resolvePayeeReferent(List<String> affirmedUtterances) {
    boolean hasIntent = affirmedUtterances.stream().anyMatch(t -> PAYEE_NEARBY.matcher(t).find());

    for (String utterance : affirmedUtterances) {
      List<Candidate> candidates = candidatesIn(utterance);
      if (candidates.isEmpty()) {
        continue; // this utterance says nothing about an ordinal — look at the next one
      }
      // Newest utterance that mentions an ordinal decides. Negated mentions are already excluded
      // by affirmed(); keep a defensive filter in case a caller passes raw text.
      List<Candidate> affirmative = candidates.stream().filter(c -> !c.negated()).toList();
      if (affirmative.isEmpty()) {
        log.info("[REFERENT] only negated ordinal mentions found; refusing to auto-select");
        return new ReferentResult(Kind.UNRESOLVED, null, null, utterance, hasIntent);
      }
      java.util.Set<Integer> distinct =
          affirmative.stream().map(Candidate::index).collect(java.util.stream.Collectors.toSet());
      if (distinct.size() > 1) {
        log.info(
            "[REFERENT] conflicting ordinal mentions {} — asking customer to clarify", distinct);
        return new ReferentResult(Kind.UNRESOLVED, null, null, utterance, hasIntent);
      }
      Candidate chosen = affirmative.get(affirmative.size() - 1); // last mention in the clause
      log.info(
          "[REFERENT] resolved index={} from clause=\"{}\"",
          chosen.index(),
          chosen.clause().substring(0, Math.min(chosen.clause().length(), 60)));
      return new ReferentResult(
          Kind.REFERENT_INDEX, chosen.index(), chosen.referentText(), chosen.clause(), hasIntent);
    }

    return new ReferentResult(Kind.UNRESOLVED, null, null, null, hasIntent);
  }

  /** Every ordinal mention in one utterance, tagged with whether its clause was negated. */
  private List<Candidate> candidatesIn(String utterance) {
    List<Candidate> out = new java.util.ArrayList<>();
    for (String raw : CLAUSE_SPLIT.split(utterance)) {
      String clause = raw.strip();
      if (clause.isEmpty()) continue;
      boolean negated = NEGATION.matcher(clause).find();
      Matcher cn = CN_ORDINAL.matcher(clause);
      while (cn.find()) {
        int idx = parseCnOrdinal(cn.group("ord"));
        if (idx < 0) continue;
        if (!nearPayee(clause, cn.start(), cn.end())) continue;
        out.add(new Candidate(idx, clause.substring(cn.start(), cn.end()), clause, negated));
      }
      Matcher en = EN_ORDINAL.matcher(clause);
      while (en.find()) {
        int idx = parseEnOrdinal(en.group("ord").toLowerCase(Locale.ROOT));
        if (idx < 0) continue;
        if (!nearPayee(clause, en.start(), en.end())) continue;
        out.add(new Candidate(idx, clause.substring(en.start(), en.end()), clause, negated));
      }
    }
    return out;
  }

  private static boolean nearPayee(String clause, int start, int end) {
    return NEAR_PAYEE.matcher(clause.substring(start, Math.min(clause.length(), end + 15))).find()
        || NEAR_PAYEE.matcher(clause.substring(0, Math.min(clause.length(), start))).find();
  }

  /** 一→0, 二→1, ... 十→9, 十一→10, 1→0, 2→1, ... 0-based. Returns -1 on failure. */
  static int parseCnOrdinal(String ord) {
    if (ord.chars().allMatch(Character::isDigit)) {
      return Integer.parseInt(ord) - 1;
    }
    return switch (ord) {
      case "一" -> 0;
      case "二" -> 1;
      case "三" -> 2;
      case "四" -> 3;
      case "五" -> 4;
      case "六" -> 5;
      case "七" -> 6;
      case "八" -> 7;
      case "九" -> 8;
      case "十" -> 9;
      case "两" -> 1;
      case "十一" -> 10;
      case "十二" -> 11;
      case "十三" -> 12;
      case "十四" -> 13;
      case "十五" -> 14;
      default -> -1;
    };
  }

  /** first→0, second→1, ..., tenth→9, last→-2 (sentinel), 1st→0, 2nd→1 */
  static int parseEnOrdinal(String ord) {
    return switch (ord) {
      case "first" -> 0;
      case "second" -> 1;
      case "third" -> 2;
      case "fourth" -> 3;
      case "fifth" -> 4;
      case "sixth" -> 5;
      case "seventh" -> 6;
      case "eighth" -> 7;
      case "ninth" -> 8;
      case "tenth" -> 9;
      case "last" -> -2;
      default -> {
        Matcher m = Pattern.compile("^(\\d+)(st|nd|rd|th)$").matcher(ord);
        if (m.matches()) {
          yield Integer.parseInt(m.group(1)) - 1;
        }
        yield -1;
      }
    };
  }
}
