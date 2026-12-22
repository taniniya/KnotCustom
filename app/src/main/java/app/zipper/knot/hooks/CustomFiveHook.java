package app.zipper.knot.hooks;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import app.zipper.knot.Knot;
import app.zipper.knot.KnotConfig;
import app.zipper.knot.LineVersion;
import app.zipper.knot.LoadParam;
import app.zipper.knot.R;
import app.zipper.knot.SettingsStore;
import app.zipper.knot.utils.LineDBUtils;
import app.zipper.knot.utils.LineTheme;
import app.zipper.knot.utils.ModuleResources;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Tanishi's five custom features (2026-12-07): read toast lives in ReadReceiptHandler, the rest
 * (read prediction, yearly report, talk shortcut, icon history) live here.
 */
public class CustomFiveHook implements BaseHook {

  public static final String KEY_READ_TOAST = "read_toast";
  public static final String KEY_READ_TOAST_GROUP = "read_toast_group";
  public static final String KEY_READ_PREDICTION = "read_prediction";
  public static final String KEY_YEARLY_REPORT = "yearly_report";
  public static final String KEY_TALK_SHORTCUT = "talk_shortcut";
  public static final String KEY_ICON_HISTORY = "icon_history";

  private static final String TIME_FMT = "yyyy-MM-dd HH:mm:ss";
  private static final int ICON_HISTORY_KEEP = 20;

  public static boolean enabled(String key) {
    return SettingsStore.get(key, true);
  }

  /** Group/room/OpenChat read toasts are opt-in (default off); 1:1 toasts follow KEY_READ_TOAST. */
  public static boolean readToastInGroupChats() {
    return SettingsStore.get(KEY_READ_TOAST_GROUP, false);
  }

  /**
   * A 1:1 talk's chatId is the partner's user MID ("u..."). Everything else is a multi-person
   * talk: groups ("c..."/"g..."), rooms ("r..."), OpenChats ("m..."), and anything unknown,
   * which is treated as multi-person so the toast stays off there.
   */
  public static boolean isOneToOneChat(String chatId) {
    return chatId != null && chatId.startsWith("u");
  }

  @Override
  public void hook(KnotConfig config, LoadParam lpparam) throws Throwable {
    if (!config.iconHistory.enabled) return;
    // Scan once per process, after LINE has settled, so icon changes are noticed even for
    // friends whose profile is never opened.
    new Handler(Looper.getMainLooper()).postDelayed(CustomFiveHook::scanIconsAsync, 20000);
  }

  // ---- 62: icon history ----

  public static void scanIconsAsync() {
    new Thread(
            () -> {
              try {
                recordIcons();
              } catch (Throwable t) {
                Knot.log("Knot: icon history scan failed: " + t);
              }
            },
            "Knot-IconHistory")
        .start();
  }

  private static void recordIcons() throws Exception {
    List<LineDBUtils.ContactPicture> contacts = LineDBUtils.getContactPictures();
    if (contacts.isEmpty()) return;
    synchronized (SettingsStore.class) {
      JSONObject store = SettingsStore.loadIconHistory();
      boolean changed = false;
      long now = System.currentTimeMillis();
      for (LineDBUtils.ContactPicture contact : contacts) {
        JSONArray entries = store.optJSONArray(contact.mid);
        if (entries == null) {
          entries = new JSONArray();
          store.put(contact.mid, entries);
        }
        JSONObject last =
            entries.length() > 0 ? entries.optJSONObject(entries.length() - 1) : null;
        if (last != null && contact.picturePath.equals(last.optString("p", ""))) continue;
        JSONObject entry = new JSONObject();
        entry.put("p", contact.picturePath);
        entry.put("t", now);
        if (contact.name != null) entry.put("n", contact.name);
        entries.put(entry);
        while (entries.length() > ICON_HISTORY_KEEP) entries.remove(0);
        changed = true;
      }
      if (changed) SettingsStore.saveIconHistory(store);
    }
  }

  /** History lines for the profile dialog, newest first; empty when nothing recorded yet. */
  public static String iconHistoryText(String mid) {
    try {
      JSONArray entries;
      synchronized (SettingsStore.class) {
        entries = SettingsStore.loadIconHistory().optJSONArray(mid);
      }
      if (entries == null || entries.length() == 0) {
        return ModuleResources.get(R.string.icon_history_empty);
      }
      SimpleDateFormat fmt = new SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault());
      StringBuilder sb = new StringBuilder();
      for (int i = entries.length() - 1; i >= 0; i--) {
        JSONObject entry = entries.optJSONObject(i);
        if (entry == null) continue;
        String path = entry.optString("p", "");
        sb.append(fmt.format(new Date(entry.optLong("t", 0L))))
            .append("  ")
            .append(path.length() > 40 ? "…" + path.substring(path.length() - 40) : path)
            .append("\n");
      }
      return sb.toString().trim();
    } catch (Throwable t) {
      return ModuleResources.get(R.string.icon_history_empty);
    }
  }

  // ---- 34: read prediction ----

  /** Average/median minutes this person takes to read my messages, from recorded history. */
  public static String readPredictionText(String mid) {
    try {
      String myMid = LineDBUtils.getMyMid();
      String myName = myMid == null ? null : LineDBUtils.resolveMemberName(myMid);
      List<Long> deltasMinutes = new ArrayList<>();
      SimpleDateFormat fmt = new SimpleDateFormat(TIME_FMT, Locale.getDefault());
      synchronized (SettingsStore.class) {
        JSONObject chats = SettingsStore.loadReadHistory().optJSONObject("c");
        if (chats != null) {
          Iterator<String> chatKeys = chats.keys();
          while (chatKeys.hasNext()) {
            JSONObject messages = chats.optJSONObject(chatKeys.next());
            messages = messages == null ? null : messages.optJSONObject("m");
            if (messages == null) continue;
            Iterator<String> msgKeys = messages.keys();
            while (msgKeys.hasNext()) {
              JSONObject msg = messages.optJSONObject(msgKeys.next());
              if (msg == null || !isMine(msg, myMid, myName)) continue;
              JSONObject readers = msg.optJSONObject("r");
              JSONObject info = readers == null ? null : readers.optJSONObject(mid);
              if (info == null) continue;
              long sent = parseTime(fmt, msg.optString("ct", ""));
              long read = parseTime(fmt, info.optString("t", ""));
              if (sent <= 0 || read < sent) continue;
              long minutes = (read - sent) / 60000L;
              if (minutes <= 7L * 24 * 60) deltasMinutes.add(minutes);
            }
          }
        }
      }
      if (deltasMinutes.isEmpty()) {
        return ModuleResources.get(R.string.read_prediction_empty);
      }
      Collections.sort(deltasMinutes);
      long sum = 0;
      for (long d : deltasMinutes) sum += d;
      long average = sum / deltasMinutes.size();
      long median = deltasMinutes.get(deltasMinutes.size() / 2);
      return ModuleResources.get(
          R.string.read_prediction_value,
          formatMinutes(average),
          formatMinutes(median),
          deltasMinutes.size());
    } catch (Throwable t) {
      return ModuleResources.get(R.string.read_prediction_empty);
    }
  }

  private static boolean isMine(JSONObject msg, String myMid, String myName) {
    String senderMid = msg.optString("sm", "");
    if (!senderMid.isEmpty()) return senderMid.equals(myMid);
    // Sender mid is not persisted in the binary history; fall back to the sender name.
    String senderName = msg.optString("sn", "");
    return myName != null && myName.equals(senderName);
  }

  private static String formatMinutes(long minutes) {
    if (minutes < 60) return minutes + " min";
    long hours = minutes / 60;
    long rest = minutes % 60;
    return rest == 0 ? hours + " h" : hours + " h " + rest + " min";
  }

  private static long parseTime(SimpleDateFormat fmt, String text) {
    try {
      Date date = fmt.parse(text);
      return date == null ? 0L : date.getTime();
    } catch (Throwable t) {
      return 0L;
    }
  }

  // ---- 42: yearly report ----

  public static void showYearlyReport(Activity activity) {
    try {
      int year = Calendar.getInstance().get(Calendar.YEAR);
      String myMid = LineDBUtils.getMyMid();
      String myName = myMid == null ? null : LineDBUtils.resolveMemberName(myMid);
      SimpleDateFormat fmt = new SimpleDateFormat(TIME_FMT, Locale.getDefault());
      Calendar cal = Calendar.getInstance();

      int myMessages = 0;
      int totalReads = 0;
      Map<String, Integer> readsByReader = new HashMap<>();
      Map<String, String> readerNames = new HashMap<>();
      Map<String, Integer> readsByChat = new HashMap<>();
      Map<String, String> chatNames = new HashMap<>();
      Map<Integer, Integer> readsByMonth = new HashMap<>();
      Map<String, long[]> speedByReader = new HashMap<>(); // mid -> {sumMinutes, count}

      synchronized (SettingsStore.class) {
        JSONObject chats = SettingsStore.loadReadHistory().optJSONObject("c");
        if (chats != null) {
          Iterator<String> chatKeys = chats.keys();
          while (chatKeys.hasNext()) {
            String chatId = chatKeys.next();
            JSONObject chat = chats.optJSONObject(chatId);
            if (chat == null) continue;
            JSONObject messages = chat.optJSONObject("m");
            if (messages == null) continue;
            Iterator<String> msgKeys = messages.keys();
            while (msgKeys.hasNext()) {
              JSONObject msg = messages.optJSONObject(msgKeys.next());
              if (msg == null || !isMine(msg, myMid, myName)) continue;
              long sent = parseTime(fmt, msg.optString("ct", ""));
              if (sent > 0) {
                cal.setTimeInMillis(sent);
                if (cal.get(Calendar.YEAR) == year) myMessages++;
              }
              JSONObject readers = msg.optJSONObject("r");
              if (readers == null) continue;
              Iterator<String> readerKeys = readers.keys();
              while (readerKeys.hasNext()) {
                String readerMid = readerKeys.next();
                JSONObject info = readers.optJSONObject(readerMid);
                if (info == null) continue;
                long read = parseTime(fmt, info.optString("t", ""));
                if (read <= 0) continue;
                cal.setTimeInMillis(read);
                if (cal.get(Calendar.YEAR) != year) continue;
                totalReads++;
                readsByReader.merge(readerMid, 1, Integer::sum);
                readerNames.put(readerMid, info.optString("n", readerMid));
                readsByChat.merge(chatId, 1, Integer::sum);
                chatNames.put(chatId, chat.optString("n", chatId));
                readsByMonth.merge(cal.get(Calendar.MONTH) + 1, 1, Integer::sum);
                if (sent > 0 && read >= sent) {
                  long[] speed = speedByReader.computeIfAbsent(readerMid, k -> new long[2]);
                  speed[0] += (read - sent) / 60000L;
                  speed[1]++;
                }
              }
            }
          }
        }
      }

      StringBuilder sb = new StringBuilder();
      sb.append(ModuleResources.get(R.string.yearly_report_my_messages, myMessages)).append("\n");
      sb.append(ModuleResources.get(R.string.yearly_report_total_reads, totalReads)).append("\n");
      String topReader = topKey(readsByReader);
      if (topReader != null) {
        sb.append(
                ModuleResources.get(
                    R.string.yearly_report_top_reader,
                    readerNames.get(topReader),
                    readsByReader.get(topReader)))
            .append("\n");
      }
      String topChat = topKey(readsByChat);
      if (topChat != null) {
        sb.append(
                ModuleResources.get(
                    R.string.yearly_report_top_chat,
                    chatNames.get(topChat),
                    readsByChat.get(topChat)))
            .append("\n");
      }
      Integer topMonth = null;
      for (Map.Entry<Integer, Integer> e : readsByMonth.entrySet()) {
        if (topMonth == null || e.getValue() > readsByMonth.get(topMonth)) topMonth = e.getKey();
      }
      if (topMonth != null) {
        sb.append(
                ModuleResources.get(
                    R.string.yearly_report_top_month, topMonth, readsByMonth.get(topMonth)))
            .append("\n");
      }
      String fastest = null;
      long fastestAvg = Long.MAX_VALUE;
      for (Map.Entry<String, long[]> e : speedByReader.entrySet()) {
        if (e.getValue()[1] < 3) continue;
        long avg = e.getValue()[0] / e.getValue()[1];
        if (avg < fastestAvg) {
          fastestAvg = avg;
          fastest = e.getKey();
        }
      }
      if (fastest != null) {
        sb.append(
            ModuleResources.get(
                R.string.yearly_report_fastest,
                readerNames.get(fastest),
                formatMinutes(fastestAvg)));
      }
      if (totalReads == 0) sb.append(ModuleResources.get(R.string.yearly_report_empty));

      LineTheme.applyDialogColors(
          new AlertDialog.Builder(activity, LineTheme.dialogTheme(activity))
              .setTitle(ModuleResources.get(R.string.yearly_report_title, year))
              .setMessage(sb.toString().trim())
              .setPositiveButton(ModuleResources.get(R.string.common_close), null)
              .show(),
          activity);
    } catch (Throwable t) {
      Knot.log("Knot: yearly report failed: " + t);
    }
  }

  private static String topKey(Map<String, Integer> counts) {
    String best = null;
    for (Map.Entry<String, Integer> e : counts.entrySet()) {
      if (best == null || e.getValue() > counts.get(best)) best = e.getKey();
    }
    return best;
  }

  // ---- 54: talk shortcut ----

  public static void pinTalkShortcut(Activity activity, String chatId) {
    try {
      ShortcutManager manager =
          (ShortcutManager) activity.getSystemService(Context.SHORTCUT_SERVICE);
      if (manager == null || !manager.isRequestPinShortcutSupported()) {
        toast(activity, ModuleResources.get(R.string.talk_shortcut_unsupported));
        return;
      }
      String chatName = LineDBUtils.resolveChatName(chatId);
      if (chatName == null || chatName.isEmpty()) chatName = chatId;

      Intent intent = new Intent();
      LineVersion.Config cfg = LineVersion.get();
      String mainActivity =
          cfg != null && !cfg.main.mainActivity.isEmpty()
              ? cfg.main.mainActivity
              : "jp.naver.line.android.activity.main.MainActivity";
      intent.setClassName(activity.getPackageName(), mainActivity);
      intent.putExtra("chatId", chatId);
      intent.setAction(Intent.ACTION_VIEW);
      intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

      ShortcutInfo.Builder builder =
          new ShortcutInfo.Builder(activity, "knot_talk_" + chatId)
              .setShortLabel(chatName)
              .setLongLabel(chatName)
              .setIntent(intent);
      int iconId = ModuleResources.drawableId("ic_knot");
      if (iconId != 0) {
        builder.setIcon(Icon.createWithResource(ModuleResources.MODULE_PACKAGE, iconId));
      }
      boolean requested = manager.requestPinShortcut(builder.build(), null);
      toast(
          activity,
          ModuleResources.get(
              requested ? R.string.talk_shortcut_requested : R.string.talk_shortcut_unsupported));
    } catch (Throwable t) {
      Knot.log("Knot: talk shortcut failed: " + t);
      toast(activity, ModuleResources.get(R.string.talk_shortcut_unsupported));
    }
  }

  private static void toast(Activity activity, String text) {
    activity.runOnUiThread(() -> Toast.makeText(activity, text, Toast.LENGTH_SHORT).show());
  }
}
