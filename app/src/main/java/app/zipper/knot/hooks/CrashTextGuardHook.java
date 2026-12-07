package app.zipper.knot.hooks;

import android.widget.TextView;
import app.zipper.knot.Knot;
import app.zipper.knot.KnotConfig;
import app.zipper.knot.LoadParam;
import app.zipper.knot.Main;
import app.zipper.knot.Reflect;
import java.lang.reflect.Method;

/**
 * Lightens "crash text" before LINE draws it: messages packed with combining marks (the stacked
 * special-character walls) make the text layout engine spin and freeze the chat. When a text
 * crossing the crash threshold is about to be set on any TextView, excess combining marks are
 * dropped (a few per base character are kept, so accents and emoji modifiers survive) and overly
 * long results are shortened. Normal texts are never touched: the check is a length gate plus a
 * combining-mark count with early exit, on the setText hot path.
 */
public class CrashTextGuardHook implements BaseHook {

  // Texts shorter than this are never even scanned.
  private static final int MIN_CHECK_LENGTH = 300;
  // A text is a crash text when its combining-mark total reaches this,
  // or when it is huge in raw length alone.
  private static final int COMBINING_LIMIT = 120;
  private static final int HUGE_LENGTH = 4000;
  // Combining marks kept per base character; the rest are dropped.
  private static final int MARKS_PER_BASE = 2;
  // Hard cap for the lightened result.
  private static final int MAX_RESULT_LENGTH = 1500;

  private static final String NOTE = "\n⚠️ 特殊文字を軽量化しました";

  @Override
  public void hook(KnotConfig config, LoadParam lpparam) throws Throwable {
    Method setText =
        Reflect.findMethodExact(
            TextView.class, "setText", CharSequence.class, TextView.BufferType.class);
    Knot.module
        .hook(setText)
        .intercept(
            chain -> {
              if (!Main.options.crashTextGuard.enabled) return chain.proceed();
              Object arg = chain.getArg(0);
              if (!(arg instanceof CharSequence)) return chain.proceed();
              CharSequence text = (CharSequence) arg;
              if (text.length() < MIN_CHECK_LENGTH) return chain.proceed();
              try {
                String lightened = lightenIfCrashy(text);
                if (lightened != null) {
                  return chain.proceed(new Object[] {lightened, chain.getArg(1)});
                }
                return chain.proceed();
              } catch (Throwable t) {
                Knot.log("Knot: CrashTextGuard setText error: " + t);
                return chain.proceed();
              }
            });
  }

  // Returns a lightened copy when the text is a crash text, otherwise null.
  static String lightenIfCrashy(CharSequence text) {
    int len = text.length();
    boolean huge = len > HUGE_LENGTH;
    int combining = 0;
    for (int i = 0; i < len; ) {
      int cp = Character.codePointAt(text, i);
      if (isMark(cp)) {
        combining++;
        if (combining >= COMBINING_LIMIT && !huge) break;
      }
      i += Character.charCount(cp);
    }
    if (!huge && combining < COMBINING_LIMIT) return null;

    StringBuilder out = new StringBuilder(Math.min(len, MAX_RESULT_LENGTH));
    int marks = 0;
    boolean truncated = false;
    for (int i = 0; i < len; ) {
      int cp = Character.codePointAt(text, i);
      i += Character.charCount(cp);
      if (isMark(cp)) {
        marks++;
        if (marks > MARKS_PER_BASE) continue;
      } else {
        marks = 0;
      }
      if (out.length() + Character.charCount(cp) > MAX_RESULT_LENGTH) {
        truncated = true;
        break;
      }
      out.appendCodePoint(cp);
    }
    if (truncated) out.append('…');
    out.append(NOTE);
    return out.toString();
  }

  private static boolean isMark(int cp) {
    int type = Character.getType(cp);
    if (type == Character.NON_SPACING_MARK
        || type == Character.ENCLOSING_MARK
        || type == Character.COMBINING_SPACING_MARK) {
      return true;
    }
    // Zero-width and bidi controls stack invisibly in the classic bombs.
    // U+200D (ZWJ) is excluded: emoji sequences join with it legitimately.
    return (cp >= 0x200B && cp <= 0x200F && cp != 0x200D)
        || (cp >= 0x202A && cp <= 0x202E)
        || (cp >= 0x2060 && cp <= 0x2064)
        || cp == 0xFEFF;
  }
}
