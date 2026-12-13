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
    return resolvePayeeReferent(utterances.recent(caller));
  }

  /** Package-visible for unit tests. */
  ReferentResult resolvePayeeReferent(List<String> affirmedUtterances) {
    boolean hasIntent = affirmedUtterances.stream().anyMatch(t -> PAYEE_NEARBY.matcher(t).find());

    // Chinese ordinals — scan each affirmed clause
    for (String clause : affirmedUtterances) {
      Matcher m = CN_ORDINAL.matcher(clause);
      while (m.find()) {
        String ord = m.group("ord");
        int idx = parseCnOrdinal(ord);
        if (idx < 0) continue;
        int end = Math.min(clause.length(), m.end() + 10);
        String tail = clause.substring(m.start(), end);
        if (NEAR_PAYEE.matcher(tail).find()) {
          log.info(
              "[REFERENT] CN ordinal parsed: ord={} → index={} clause=\"{}\"",
              ord,
              idx,
              clause.substring(0, Math.min(clause.length(), 60)));
          return new ReferentResult(
              Kind.REFERENT_INDEX, idx, clause.substring(m.start(), m.end()), clause, hasIntent);
        }
      }
    }

    // English ordinals
    for (String clause : affirmedUtterances) {
      Matcher m = EN_ORDINAL.matcher(clause);
      while (m.find()) {
        String ord = m.group("ord").toLowerCase(Locale.ROOT);
        int idx = parseEnOrdinal(ord);
        if (idx < 0) continue;
        int end = Math.min(clause.length(), m.end() + 15);
        String tail = clause.substring(m.start(), end);
        if (NEAR_PAYEE.matcher(tail).find()) {
          log.info(
              "[REFERENT] EN ordinal parsed: ord={} → index={} clause=\"{}\"",
              ord,
              idx,
              clause.substring(0, Math.min(clause.length(), 60)));
          return new ReferentResult(
              Kind.REFERENT_INDEX, idx, clause.substring(m.start(), m.end()), clause, hasIntent);
        }
      }
    }

    return new ReferentResult(Kind.UNRESOLVED, null, null, null, hasIntent);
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
