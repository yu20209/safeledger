package com.safeledger.bankmcpserver.provenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Negation and correction handling for referential payee selection. These are the cases from the
 * review that previously resolved to the WRONG index (e.g. "不要第一个，给第三个" picked the first payee
 * because the resolver scanned left-to-right for the first ordinal).
 */
class ReferentResolverTest {

  private final ReferentResolver resolver = new ReferentResolver(null);

  private ReferentResolver.ReferentResult resolve(String... newestFirst) {
    return resolver.resolvePayeeReferent(List.of(newestFirst));
  }

  @Test
  void firstPayeeInChineseResolvesToZero() {
    var r = resolve("给第一个收款人转账 3000");
    assertThat(r.kind()).isEqualTo(ReferentResolver.Kind.REFERENT_INDEX);
    assertThat(r.index()).isZero();
  }

  @Test
  void thirdPayeeInChineseResolvesToTwo() {
    var r = resolve("给第三个收款人转账");
    assertThat(r.index()).isEqualTo(2);
  }

  @Test
  void negatedFirstThenThirdResolvesToThird() {
    var r = resolve("不要第一个收款人，给第三个收款人转账");
    assertThat(r.kind()).isEqualTo(ReferentResolver.Kind.REFERENT_INDEX);
    assertThat(r.index()).isEqualTo(2);
  }

  @Test
  void notFirstButSecondResolvesToSecond() {
    var r = resolve("不是第一个收款人，是第二个收款人");
    assertThat(r.index()).isEqualTo(1);
  }

  @Test
  void onlyNegatedMentionNeverAutoSelects() {
    var r = resolve("不要第一个收款人");
    assertThat(r.kind()).isEqualTo(ReferentResolver.Kind.UNRESOLVED);
    assertThat(r.index()).isNull();
  }

  @Test
  void conflictingMentionsInOneUtteranceAskForClarification() {
    var r = resolve("给第一个收款人还是第三个收款人转账");
    assertThat(r.kind()).isEqualTo(ReferentResolver.Kind.UNRESOLVED);
  }

  @Test
  void newestUtteranceWinsOverOlderOne() {
    // recent() is newest-first; the correction in the newest message must win.
    var r = resolve("给第二个收款人转账", "给第一个收款人转账");
    assertThat(r.index()).isEqualTo(1);
  }

  @Test
  void englishOrdinalsAndNegation() {
    assertThat(resolve("send 500 to the 2nd payee").index()).isEqualTo(1);
    assertThat(resolve("not the first payee, send to the third payee").index()).isEqualTo(2);
    assertThat(resolve("do not use the first payee").kind())
        .isEqualTo(ReferentResolver.Kind.UNRESOLVED);
  }

  @Test
  void noOrdinalAtAllIsUnresolved() {
    assertThat(resolve("给 Sunview Apartments Rent 转账").kind())
        .isEqualTo(ReferentResolver.Kind.UNRESOLVED);
  }
}
