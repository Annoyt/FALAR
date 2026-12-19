package dev.agenttranslator;

import java.util.*;

/** «Переспросить» (RepeatAsk): просьба по-португальски, сомнительные слова по отрезкам, когда видна кнопка.
 *  Запуск: bash bench/apk/test.sh. */
public class RepeatAskTest {
  int fails = 0, checks = 0;
  void ok(boolean c, String what) { checks++; if (!c) { fails++; System.out.println("  ПРОВАЛ: " + what); } }
  void eq(Object a, Object b, String what) { ok(Objects.equals(a, b), what + ": " + a + " ≠ " + b); }

  public int run() {
    eq(RepeatAsk.phrase(Arrays.asList("dia")), "Desculpe, não entendi a palavra «dia». Pode repetir?", "R1 одно слово — в просьбе");
    eq(RepeatAsk.phrase(Arrays.asList("dia", "bem")), "Desculpe, não entendi as palavras «dia» e «bem». Pode repetir?", "R2 два слова");
    eq(RepeatAsk.phrase(Arrays.asList("a", "b", "c")), "Desculpe, não entendi bem. Pode repetir mais devagar?", "R3 больше двух — общая просьба");
    eq(RepeatAsk.phrase(new ArrayList<>()), "Desculpe, não entendi bem. Pode repetir mais devagar?", "R3 слов нет — общая");
    eq(RepeatAsk.phrase(null), "Desculpe, não entendi bem. Pode repetir mais devagar?", "R3 null — общая");
    eq(RepeatAsk.phrase(Arrays.asList("dia", "dia", " ")), "Desculpe, não entendi a palavra «dia». Pode repetir?", "R4 повторы и пустые не считаются");
    eq(RepeatAsk.words("Bom dia, tudo bem?", new int[]{4, 7, 14, 17}), Arrays.asList("dia", "bem"), "R5 слова по отрезкам");
    eq(RepeatAsk.words("Bom dia", new int[]{4, 7, 5, 99, 6, 6}), Arrays.asList("dia"), "R5 отрезок за текстом и пустой — пропускаются");
    eq(RepeatAsk.words(null, new int[]{0, 1}).size(), 0, "R5 нет текста");
    ok(RepeatAsk.show(true, "pt2ru", new int[]{4, 7}, false), "R6 включено, собеседник, есть сомнения — видна");
    ok(!RepeatAsk.show(false, "pt2ru", new int[]{4, 7}, false), "R6 выключено — не видна");
    ok(!RepeatAsk.show(true, "ru2pt", new int[]{4, 7}, false), "R6 своя реплика — не видна");
    ok(!RepeatAsk.show(true, "pt2ru", new int[0], false), "R6 сомнений нет — не видна");
    ok(!RepeatAsk.show(true, "pt2ru", new int[]{4, 7}, true), "R6 уже переспросили — не видна");
    ok(RepeatAsk.recent(1000, 1000 + 60_000) && RepeatAsk.recent(1000, 1000 + RepeatAsk.RECENT_MS), "R7 просьба минуту назад и на границе — недавняя");
    ok(!RepeatAsk.recent(1000, 1001 + RepeatAsk.RECENT_MS) && !RepeatAsk.recent(0, 5000) && !RepeatAsk.recent(5000, 1000),
        "R7 давно, не было или «из будущего» — нет");
    return fails;
  }

  public static void main(String[] x) {
    RepeatAskTest t = new RepeatAskTest(); int f = t.run();
    System.out.println(f == 0 ? "RepeatAsk: " + t.checks + " проверок, все прошли" : "RepeatAsk: провалов " + f + " из " + t.checks);
    System.exit(f == 0 ? 0 : 1);
  }
}
