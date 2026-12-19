package dev.agenttranslator;

import java.util.*;

/** «Переспросить» — экспериментально, выключено по умолчанию (владелец 01.11: «сделай этот функционал добавив его
 *  включателем из раздела экспериментальные функции»). Если в реплике собеседника есть сомнительные слова (WordConf),
 *  под крупным текстом — кнопка; по нажатию Falar показывает собеседнику и произносит по-португальски просьбу
 *  повторить — с самими словами, если их одно-два, а реплика помечается «повторено» (Chats, поле `again`).
 *
 *  Почему так: подсказки вариантов слова не прошли (results/2026-10-27-asr-confidence.md, шаги 11–12: верное слово
 *  есть среди вариантов распознавателя лишь в трети случаев), а сомнительное слово неверно примерно в каждом втором
 *  случае — проще и надёжнее переспросить. */
final class RepeatAsk {
  /** Настройка: включено ли («Экспериментальное» в настройках). */
  static final String PREF = "exp_repeat";
  /** Слов в просьбе, не больше: больше — общая просьба повторить всё. */
  static final int MAX_WORDS = 2;
  /** Сколько после просьбы экран (вернулись в приложение, открыли разговор) показывает её, а не переспрошенную реплику. */
  static final long RECENT_MS = 10 * 60_000L;

  /** Просьба недавняя: экран показывает её, пока собеседник не ответил. againAt — метка `again` реплики (0 — нет). */
  static boolean recent(long againAt, long now) {
    return againAt > 0 && now >= againAt && now - againAt <= RECENT_MS;
  }

  /** Просьба повторить по-португальски: с самими словами (одно-два), иначе общая. */
  static String phrase(List<String> words) {
    List<String> w = new ArrayList<>();
    if (words != null) for (String s : words) if (s != null && !s.trim().isEmpty() && !w.contains(s.trim())) w.add(s.trim());
    if (w.isEmpty() || w.size() > MAX_WORDS) return "Desculpe, não entendi bem. Pode repetir mais devagar?";
    if (w.size() == 1) return "Desculpe, não entendi a palavra «" + w.get(0) + "». Pode repetir?";
    return "Desculpe, não entendi as palavras «" + w.get(0) + "» e «" + w.get(1) + "». Pode repetir?";
  }

  /** Сомнительные слова текста по отрезкам WordConf, по порядку; отрезок за пределами текста пропускается. */
  static List<String> words(String text, int[] spans) {
    List<String> out = new ArrayList<>();
    if (text == null || spans == null) return out;
    for (int k = 0; k + 1 < spans.length; k += 2) {
      int a = spans[k], b = spans[k + 1];
      if (a < 0 || b > text.length() || a >= b) continue;
      out.add(text.substring(a, b));
    }
    return out;
  }

  /** Показывать ли кнопку: включено, реплика собеседника (pt2ru), в ней есть сомнительные слова, ещё не переспрашивали. */
  static boolean show(boolean on, String dir, int[] spans, boolean again) {
    return on && dir != null && dir.startsWith("pt") && spans != null && spans.length >= 2 && !again;
  }

  private RepeatAsk() {}
}
