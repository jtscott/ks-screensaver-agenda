// SPDX-License-Identifier: Apache-2.0
package agenda.ks;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import android.os.Handler;
import android.os.Looper;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Shows the agenda card over the screensaver. The plugin reads each listed
 * calendar through KS's own Home Assistant connection, so it needs no token
 * and no helper sensor, and shows or hides one overlay with the screensaver.
 */
public final class AgendaPlugin implements KioskPlugin {
    static final String OVERLAY = "agenda";
    static final String SAVER_EVENT = "screensaver.state";
    /** Whether the Clock screensaver shows its Night colors, and which. */
    static final String APPEARANCE_EVENT = "screensaver.appearance";
    /** A Home Assistant time trigger: plugins have no timer of their own. */
    static final String REFRESH = "refresh";
    /** The Calendar field of each Calendars row, whose picker lists the calendar entities. */
    static final String CALENDAR_CHOICES = "calendars.calendar";
    /** The App setting, whose picker lists the launcher apps a plugin may open. */
    static final String APP_CHOICES = "app";
    /** A one-answer subscription, numbered per attempt: render_template is the light way to list one domain's entities. */
    static final String LIST = "calendarList";
    /** The calendars under Settings > Calendar, for "The kiosk's calendars". */
    static final String CALENDARS_EVENT = "calendars.state";
    /** A profile switch can hide or show a private calendar without a calendars.state event. */
    static final String USER_EVENT = "user.state";
    /**
     * The most bytes one character of a name can take in the event KS measures, utf8.encode(jsonEncode(...)): Dart writes
     * control characters as six-byte escapes such as \u000b, and anything else in at most four UTF-8 bytes.
     */
    static final int NAME_CHAR_BYTES = 6;
    /**
     * [rows, total]: [[entity_id, name], ...] by name and how many calendars HA has. HA sends it as JSON. The rows stop at
     * KS's 200 choices or at 25,000 bytes, counting each name character at NAME_CHAR_BYTES (entity IDs are ASCII), so the
     * answer stays under KS's 30 KB event limit with room for the event's own fields.
     */
    static final String LIST_TEMPLATE = "{%- set ns = namespace(rows=[], size=0) -%}"
        + "{%- for s in states.calendar | sort(attribute='name') -%}"
        + "{%- set name = s.name[:80] -%}{%- set cost = (s.entity_id | length) + (name | length) * " + NAME_CHAR_BYTES + " + 8 -%}"
        + "{%- if ns.rows | length < 200 and ns.size + cost <= 25000 -%}"
        + "{%- set ns.rows = ns.rows + [[s.entity_id, name]] -%}{%- set ns.size = ns.size + cost -%}{%- endif -%}"
        + "{%- endfor -%}{{ [ns.rows, states.calendar | count] }}";

    /** Volatile, with settings, for the retries, which check them on the main thread. */
    private volatile PluginHost host;
    /** Volatile for the hold's retry, which checks it on the main thread; everything else runs on KS's plugin worker. */
    private volatile boolean alive;
    private volatile AgendaSettings settings;
    private volatile int saverRevision;
    private int appearanceRevision;
    private volatile boolean awaitingAlarm;
    private boolean alarmActive;
    /** [text, background] while the Clock shows its Night colors, else null. */
    private int[] night;
    /** The appearance hides widgets, blanks the screen or shows Now Playing. */
    private boolean cleared;
    /** Hidden while KS says whether the screensaver still runs, after whatever cleared the card let go or the view went. */
    private boolean held;
    /** The last appearance had a view, so a null view next means the screensaver is ending or turning Dim. */
    private boolean viewed;
    private int[] shownNight;
    /** Null until KS answers or sends the first screensaver state. */
    private Boolean saverActive;
    private boolean previewing;
    private boolean noHomeAssistant;
    /** Whether the card can show, with the screensaver or a preview, as follow last saw it. */
    private boolean visible;
    /** Whether the 10-minute refresh is subscribed. It runs only while the card can show. */
    private boolean following;
    /** Numbers each subscribe, so a late reply to an earlier one cannot overwrite the status. */
    private int subscribeAttempt;
    /** Numbers each app listing, so a reply to a canceled or older one publishes nothing. */
    private int appAttempt;
    private boolean appListing;
    /** The App field's Refresh run waiting on the app list, or null. */
    private String appRun;
    /** The key of the listing under way, or null. Each attempt has its own, so a late reply to an older one is ignored. */
    private String listKey;
    private int listAttempt;
    /** The Refresh run waiting on that list, or null when the settings page asked for it. */
    private String listRun;
    /** Why the 10-minute refresh is not running, or null while it is. */
    private String refreshError;
    /** get_events calls still out. KS answers each within 25 seconds, with a timeout at worst. */
    private int pending;
    /** The queued fetchAgain is the one retry of a batch KS turned partly away. */
    private boolean busyRetry;
    /** A read was asked for while calls were out, so one runs when they are all back. */
    private boolean fetchAgain;
    /** That read came from start or a settings change, so it runs even if the card is hidden by then. */
    private boolean fetchAgainRequired;
    /** Every read waiting was a retry of missing calendars, so it reads only those. */
    private boolean fetchAgainMissingOnly;
    /** The latest answer per calendar. It stays until the next one lands, so a refresh never blanks the card. */
    private final Map<String, List<AgendaEvent>> fetched = new HashMap<>();
    /** The span each calendar's latest answer was read for, so the empty message knows what it covers. */
    private final Map<String, Agenda.Window> readWindows = new HashMap<>();
    private final Map<String, String> errors = new LinkedHashMap<>();
    /** Calendars Home Assistant has no entity for (yet), as {retry at, delay} in ms: skipped until then, so HA's log stays quiet. */
    private final Map<String, long[]> missing = new HashMap<>();
    /** Only the latest queued read for missing calendars runs; it is timed for the earliest one due. */
    private int missingToken;
    /** When the armed retry fires, by the clock, or MAX_VALUE with none armed. A later calendar never replaces an earlier retry. */
    private long missingQueuedAt = Long.MAX_VALUE;
    /** The kiosk's shown calendars as {entity, name, color}, hidden chips left out, in KS order; null until KS answers. */
    private volatile List<String[]> kiosk;
    /** Bumped by each calendars.state, profile switch and source change, so an older getCalendars answer is ignored. */
    private volatile int kioskRevision;
    /** Subscribed to calendars.state. Turned off, or not yet subscribed, no read runs. */
    private volatile boolean kioskWatching;
    /** KS 2026.12.16 and older know no calendars.state: the rows stand in. */
    private volatile boolean kioskUnsupported;
    /** How many calendars the kiosk shows, before the cap of MAX_CALENDARS. */
    private int kioskTotal;
    /** Bumped by start, stop and turning the source off, not by events, so a subscribe retry outlives calendars.state. */
    private int kioskWatchGeneration;
    private Map<String, AgendaSettings.Style> shownCalendars;
    private List<AgendaEvent> events = Collections.emptyList();
    private boolean shown;
    private List<AgendaEvent> shownEvents;
    private AgendaSettings shownSettings;
    private String shownEmpty;
    private Agenda.Window shownCovered;
    /** Null for the device's clock and current zone. Tests fix the time and the zone. */
    Clock clock;
    /** Runs a task later on the main thread. The tests run it by hand. */
    Later later = (task, millis) -> new Handler(Looper.getMainLooper()).postDelayed(task, millis);

    interface Later {
        void run(Runnable task, long millis);
    }

    @Override public synchronized void start(PluginHost host, Map<String, Object> values) {
        this.host = host;
        alive = true;
        settings = AgendaSettings.parse(values);
        // A restart on the same object starts from nothing, so nothing from the last session shows before its reads.
        saverRevision++;
        appearanceRevision++;
        awaitingAlarm = false;
        alarmActive = false;
        night = null;
        shownNight = null;
        cleared = false;
        held = false;
        viewed = false;
        saverActive = null;
        previewing = false;
        noHomeAssistant = false;
        visible = false;
        following = false;
        subscribeAttempt++;
        appAttempt++;
        appListing = false;
        appRun = null;
        listKey = null;
        listRun = null;
        refreshError = null;
        pending = 0;
        fetchAgain = false;
        fetchAgainRequired = false;
        fetchAgainMissingOnly = false;
        busyRetry = false;
        fetched.clear();
        readWindows.clear();
        errors.clear();
        missing.clear();
        missingToken++;
        missingQueuedAt = Long.MAX_VALUE;
        events = Collections.emptyList();
        shown = false;
        shownEvents = null;
        shownSettings = null;
        shownEmpty = null;
        shownCovered = null;
        kiosk = null;
        kioskRevision++;
        kioskWatching = false;
        kioskUnsupported = false;
        kioskTotal = 0;
        shownCalendars = null;
        host.subscribe(SAVER_EVENT);
        // Before the first fetch, so KS too old for it reads the rows there; calendars() is empty until the answer.
        kioskWatchGeneration++;
        watchKiosk(host, 1, kioskWatchGeneration, false, false);
        try {
            host.subscribe("alarm.state");
            awaitingAlarm = true;
        } catch (IllegalArgumentException olderHost) {
            // KS before 2026.11.30 has no alarm events.
        }
        try {
            host.subscribe(APPEARANCE_EVENT);
            final int seen = appearanceRevision;
            host.executeCommand("getScreensaverAppearance", Collections.<String, Object>emptyMap(), on(host, (ok, data, error) -> {
                if (!alive || seen != appearanceRevision || !ok || !(data instanceof Map)) return;
                appearance((Map<?, ?>) data);
            }));
        } catch (IllegalArgumentException olderHost) {
            // KS 2026.10.39 and older ignore minAppVersion and know no such event: the card keeps its own colors.
        }
        ask(host, saverRevision, 0);
        fetch(true);
        // Six calendar reads and two KS commands can already occupy all eight slots.
        readAlarm(host, 1);
        // Last: the six reads its answer starts need the slots the reads above free.
        readKiosk(host, 1, kioskRevision, false);
        refresh();
    }

    private void readAlarm(final PluginHost host, final int delaySeconds) {
        if (!alive || !awaitingAlarm) return;
        try {
            host.executeCommand("getAlarmState", Collections.<String, Object>emptyMap(), on(host, (ok, data, error) -> {
                if (!alive || !awaitingAlarm) return; // An event already supplied a newer phase.
                if (ok && data instanceof Map && alarm(((Map<?, ?>) data).get("phase"))) return;
                retryAlarm(host, delaySeconds);
            }));
        } catch (IllegalStateException busy) {
            retryAlarm(host, delaySeconds);
        }
    }

    private void retryAlarm(PluginHost host, int delaySeconds) {
        after(host, () -> readAlarm(host, Math.min(30, delaySeconds * 2)), delaySeconds * 1000L);
    }

    /** A KS callback, run under the lock the main-thread retries take, and dropped once its session has ended. */
    private PluginHost.CommandCallback on(final PluginHost sent, final PluginHost.CommandCallback callback) {
        return (ok, data, error) -> {
            synchronized (this) {
                if (alive && sent == host) callback.onResult(ok, data, error);
            }
        };
    }

    /**
     * Runs a retry later on the main thread, under the same lock as KS's worker calls into the plugin, and only while
     * the session it was made for lasts. The host calls inside never block. A throw there would end KS.
     */
    private void after(final PluginHost sent, final Runnable task, long millis) {
        later.run(() -> {
            synchronized (this) {
                if (!alive || sent != host) return;
                try {
                    task.run();
                } catch (RuntimeException gone) {
                    // Revoked or over KS's limits in between: this retry does nothing.
                }
            }
        }, millis);
    }

    /**
     * Subscribes calendars.state and user.state while the source is the kiosk's calendars, then reads getCalendars if
     * read is set; start reads last, after its other reads, so the calendar reads that follow the answer have room.
     * Each try carries the revision it was made for, so one from before a source change or restart does nothing.
     */
    private void watchKiosk(final PluginHost host, final int delaySeconds, final int generation, final boolean read, final boolean retry) {
        if (!watching(host, generation) || !settings.kioskCalendars || kioskWatching || kioskUnsupported) return;
        try {
            host.subscribe(CALENDARS_EVENT);
        } catch (IllegalArgumentException olderHost) {
            // KS 2026.12.16 and older: the rows. Start and settings changes read them next; a retry reads them now,
            // on the main thread but under the lock, as there is no way back onto the worker.
            kioskUnsupported = true;
            if (retry) fetch(true);
            return;
        } catch (IllegalStateException busy) {
            after(host, () -> watchKiosk(host, Math.min(30, delaySeconds * 2), generation, true, true), delaySeconds * 1000L);
            return;
        }
        // Under the lock, so no unwatch can come between the subscribe and this.
        kioskWatching = true;
        watchUser(host, 1, generation);
        if (read) readKiosk(host, 1, kioskRevision, false);
    }

    private boolean watching(PluginHost host, int generation) {
        return alive && host == this.host && generation == kioskWatchGeneration;
    }

    private boolean current(PluginHost host, int revision) {
        return alive && host == this.host && revision == kioskRevision;
    }

    private void watchUser(final PluginHost host, final int delaySeconds, final int generation) {
        if (!watching(host, generation) || !kioskWatching) return;
        try {
            host.subscribe(USER_EVENT);
        } catch (IllegalArgumentException olderHost) {
            // KS 2026.12.27 and older: a profile switch shows up at the next calendars.state.
        } catch (IllegalStateException busy) {
            after(host, () -> watchUser(host, Math.min(30, delaySeconds * 2), generation), delaySeconds * 1000L);
        }
    }

    /** switched: a profile switch asked for it, so a failure must not leave the last profile's calendars up. */
    private void readKiosk(final PluginHost host, final int delaySeconds, final int revision, final boolean switched) {
        if (!current(host, revision) || !kioskWatching) return;
        try {
            host.executeCommand("getCalendars", Collections.<String, Object>emptyMap(), on(host, (ok, data, error) -> {
                if (revision != kioskRevision) return; // an event, a profile switch or a source change came since
                if (ok && data instanceof Map && kioskList(((Map<?, ?>) data).get("calendars"))) return;
                // A timeout or failure: KS that knows the event knows the read, so this never means unsupported.
                failedKiosk(host, delaySeconds, revision, switched);
            }));
        } catch (IllegalStateException busy) {
            failedKiosk(host, delaySeconds, revision, switched);
        }
    }

    private void failedKiosk(PluginHost host, int delaySeconds, int revision, boolean switched) {
        if (switched && kiosk != null) {
            kiosk = null;
            kioskTotal = 0;
            merge();
            refresh();
        }
        after(host, () -> readKiosk(host, Math.min(30, delaySeconds * 2), revision, false), delaySeconds * 1000L);
    }

    /** Turning the source off: KS stops sending, and the next turn on starts from nothing. */
    private void unwatchKiosk() {
        kioskRevision++;
        kioskWatchGeneration++;
        kiosk = null;
        kioskTotal = 0;
        if (!kioskWatching) return;
        kioskWatching = false;
        try {
            host.unsubscribe(CALENDARS_EVENT);
            host.unsubscribe(USER_EVENT);
        } catch (RuntimeException gone) {
            // Nothing left to stop.
        }
    }

    /**
     * Takes getCalendars' or calendars.state's list. Events from calendars that left go at once, even with reads out,
     * so a hidden chip or a private calendar never stays on the card; only a new calendar reads. False if not a list.
     */
    private boolean kioskList(Object raw) {
        if (!(raw instanceof List)) return false;
        List<String[]> next = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object item : (List<?>) raw) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> c = (Map<?, ?>) item;
            Object entity = c.get("entity"), name = c.get("name"), color = c.get("color");
            if (!(entity instanceof String) || !((String) entity).startsWith("calendar.") || Boolean.TRUE.equals(c.get("hidden"))
                || !seen.add((String) entity)) continue;
            next.add(new String[] {(String) entity, name instanceof String ? ((String) name).trim() : "",
                color instanceof String ? (String) color : AgendaSettings.DEFAULT_COLOR});
        }
        Set<String> before = new HashSet<>(calendars().keySet());
        kiosk = next;
        kioskTotal = next.size();
        Set<String> now = calendars().keySet();
        fetched.keySet().retainAll(now);
        errors.keySet().retainAll(now);
        missing.keySet().retainAll(now);
        readWindows.keySet().retainAll(now);
        merge();
        refresh();
        if (!before.containsAll(now)) fetch(true);
        return true;
    }

    /**
     * The calendars to read and show. From the kiosk: its shown calendars in its order, at most MAX_CALENDARS, in its
     * colors and chip names, and none before it answers, so the rows never show then. A row for the same calendar adds
     * its own name, its icon and its filters. Otherwise, and on KS too old for the kiosk's calendars, the rows.
     */
    Map<String, AgendaSettings.Style> calendars() {
        if (!settings.kioskCalendars || kioskUnsupported) return settings.calendars;
        List<String[]> known = kiosk;
        if (known == null) return Collections.emptyMap();
        Map<String, AgendaSettings.Style> out = new LinkedHashMap<>();
        for (String[] calendar : known) {
            if (out.size() == AgendaSettings.MAX_CALENDARS) break;
            AgendaSettings.Style row = settings.calendars.get(calendar[0]);
            out.put(calendar[0], new AgendaSettings.Style(calendar[2], row != null && !row.name.isEmpty() ? row.name : calendar[1],
                row != null ? row.icon : "", row != null ? row.filters : Collections.<AgendaSettings.Filter>emptyList()));
        }
        return Collections.unmodifiableMap(out);
    }

    private boolean alarm(Object phase) {
        boolean active = "sunrise".equals(phase) || "ringing".equals(phase);
        if (!active && !"snoozed".equals(phase) && !"idle".equals(phase)) return false;
        if (awaitingAlarm || active != alarmActive) {
            boolean wasActive = alarmActive;
            awaitingAlarm = false;
            alarmActive = active;
            visibility(wasActive);
        }
        return true;
    }

    private void appearance(Map<?, ?> appearance) {
        boolean wasCleared = cleared, wasViewed = viewed;
        Object view = appearance.get("view");
        viewed = view != null;
        night = night(appearance);
        cleared = Boolean.TRUE.equals(appearance.get("widgetsHidden")) || "blank".equals(view)
            || Boolean.TRUE.equals(appearance.get("nowPlaying"));
        visibility(wasCleared || (wasViewed && view == null));
    }

    private void visibility(boolean confirmSaver) {
        // KS can clear its face or end an alarm just before announcing the screensaver has ended.
        if (held || confirmSaver) {
            saverRevision++;
            held = !alarmActive && !cleared && !Boolean.FALSE.equals(saverActive);
            if (held) ask(host, saverRevision, 0);
        }
        refresh();
    }

    /**
     * Reads the screensaver state at startup or before restoring cards. KS refuses while the plugin's own requests fill its
     * budget. Each of those answers or times out within 30 seconds (Home Assistant calls; KS commands within 10) and
     * frees its slot once its callback has run, so retries a second apart get through. After 40 the card waits for KS's next screensaver event. A retry only sends the read; its answer comes on the worker.
     */
    private void ask(final PluginHost host, final int revision, final int attempt) {
        try {
            host.executeCommand("isScreensaverActive", Collections.<String, Object>emptyMap(), on(host, (ok, data, error) -> {
                // A new event or confirmation supersedes this read.
                if (!alive || revision != saverRevision) return;
                if (!ok || !(data instanceof Boolean)) {
                    retrySaver(host, revision, attempt);
                    return;
                }
                saverActive = Boolean.TRUE.equals(data);
                held = false;
                refresh();
            }));
        } catch (IllegalStateException busy) {
            retrySaver(host, revision, attempt);
        }
    }

    private void retrySaver(PluginHost host, int revision, int attempt) {
        if (attempt < 40) after(host, () -> {
            if (revision == saverRevision) ask(host, revision, attempt + 1);
        }, 1_000);
    }


    /**
     * [text, background] from getScreensaverAppearance or its event while the Clock shows Night colors, else null. The
     * Flip style's card color goes behind the card, or the night background. Colors are ARGB numbers: one above 2^31
     * arrives as a Long (or a Double), where intValue would clamp a Double, so the low 32 bits come through longValue.
     */
    static int[] night(Map<?, ?> appearance) {
        Object text = appearance.get("textColor"), card = appearance.get("cardColor"), background = appearance.get("backgroundColor");
        if (!Boolean.TRUE.equals(appearance.get("night")) || !(text instanceof Number)) return null;
        Object behind = card instanceof Number ? card : background instanceof Number ? background : null;
        return new int[] {(int) ((Number) text).longValue(), behind == null ? 0xFF000000 : (int) ((Number) behind).longValue()};
    }

    @Override public synchronized void configure(Map<String, Object> values) {
        AgendaSettings next = AgendaSettings.parse(values);
        Set<String> before = calendars().keySet();
        boolean wasKiosk = settings.kioskCalendars;
        int days = settings.days;
        settings = next;
        if (wasKiosk && !next.kioskCalendars) unwatchKiosk();
        else if (!wasKiosk && next.kioskCalendars) {
            unwatchKiosk(); // a read from before the last turn off must not count
            watchKiosk(host, 1, kioskWatchGeneration, true, false);
        }
        Set<String> now = calendars().keySet();
        // Names, icons, colors and filters only redraw; different calendars or days read again.
        boolean refetch = !now.equals(before) || next.days != days;
        fetched.keySet().retainAll(now);
        errors.keySet().retainAll(now);
        missing.keySet().retainAll(now);
        readWindows.keySet().retainAll(now);
        merge();
        if (refetch) fetch(true);
        refresh();
    }

    @Override public synchronized void execute(String command, Map<String, Object> arguments) {
        if ("preview".equals(command)) previewing = true;
        else if ("endPreview".equals(command)) previewing = false;
        else throw new IllegalArgumentException("Unknown command " + command);
        refresh();
    }

    @Override public synchronized void onEvent(String event, Map<String, Object> payload) {
        if (event.equals("ks." + SAVER_EVENT)) {
            saverRevision++;
            saverActive = Boolean.TRUE.equals(payload.get("active"));
            held = false;
            refresh();
        } else if (event.equals("ks." + APPEARANCE_EVENT)) {
            appearanceRevision++;
            appearance(payload);
        } else if (event.equals("ks.alarm.state")) {
            alarm(payload.get("phase"));
        } else if (event.equals("ks." + CALENDARS_EVENT)) {
            if (!kioskWatching) return; // sent before the source was turned off
            Object calendars = payload.get("calendars");
            if (calendars instanceof List) {
                kioskRevision++;
                kioskList(calendars);
            } else {
                readKiosk(host, 1, kioskRevision, false); // a payload this cannot read: ask instead
            }
        } else if (event.equals("ks." + USER_EVENT)) {
            // A private calendar comes or goes with the profile, and calendars.state may not say so.
            if (!kioskWatching) return;
            kioskRevision++;
            readKiosk(host, 1, kioskRevision, true);
        } else if (event.equals("ks.ha.subscription." + REFRESH)) {
            Object type = payload.get("type");
            if ("ended".equals(type)) {
                // HA refused the subscription after a reconnect, so no more refreshes come.
                Object error = payload.get("error");
                Object message = error instanceof Map ? ((Map<?, ?>) error).get("message") : null;
                refreshError = message != null ? message.toString() : "ended";
                report();
            } else if ("event".equals(type) || "resubscribed".equals(type)) {
                // A reconnect may have missed changes, so it reads again too. HA likely restarted: missing calendars start over.
                boolean reconnected = "resubscribed".equals(type);
                if (reconnected) {
                    missing.clear();
                    missingToken++;
                    missingQueuedAt = Long.MAX_VALUE;
                }
                refreshError = null;
                // Required after a reconnect, so a calendar a late answer from before put back is still read now.
                fetch(reconnected);
            }
        } else if (event.equals("settings.page")) {
            // Read the calendars while someone looks at the settings, so the picker is fresh without polling.
            if (Boolean.TRUE.equals(payload.get("open"))) {
                listCalendars(null);
                listApps(null);
            }
        } else if (event.equals("settings.choices")) {
            if (CALENDAR_CHOICES.equals(payload.get("key"))) listCalendars((String) payload.get("run"));
            else if (APP_CHOICES.equals(payload.get("key"))) listApps((String) payload.get("run"));
        } else if (listKey != null && event.equals("ks.ha.subscription." + listKey)) {
            Object type = payload.get("type");
            Object answer = payload.get("event");
            if ("event".equals(type) && answer instanceof Map) {
                Object error = ((Map<?, ?>) answer).get("error");
                if (error != null) listed("error", "Home Assistant could not list the calendars: " + error);
                else publish(((Map<?, ?>) answer).get("result"));
            } else if ("too_large".equals(type)) {
                listed("error", "The calendar list is too large for Kiosk Satellite. Press Refresh to try again.");
            } else if ("ended".equals(type) || "overflow".equals(type)) {
                listed("error", "Home Assistant stopped listing the calendars. Press Refresh to try again.");
            }
        } else if (event.equals("settings.cancel")) {
            // A canceled Refresh needs no answer, so the listing stops instead of reconnecting for nothing.
            if (listRun != null && listRun.equals(payload.get("run"))) {
                listRun = null;
                listed(null, null);
            } else if (appRun != null && appRun.equals(payload.get("run"))) {
                appRun = null;
                appListing = false;
                appAttempt++;
            }
        }
    }

    /** Lists the calendar entities in the Calendar picker, so no other kind of entity can be picked. */
    private void listCalendars(String run) {
        if (!alive || host == null) return;
        // The settings page opening joins a listing on its way without dropping the Refresh run waiting on it.
        if (run != null || listKey == null) listRun = run;
        if (listKey != null) return; // the answer on its way finishes this run too
        if (noHomeAssistant) {
            listed("error", "Listing calendars needs Kiosk Satellite 2026.10.35 or later.");
            return;
        }
        Map<String, Object> message = new HashMap<>();
        message.put("type", "render_template");
        message.put("template", LIST_TEMPLATE);
        message.put("report_errors", true);
        final String key = LIST + ++listAttempt;
        listKey = key;
        try {
            host.haSubscribe(key, message, on(host, (ok, data, error) -> {
                if (!ok && key.equals(listKey)) listed("error", "Home Assistant could not list the calendars: " + error);
            }));
        } catch (IllegalStateException busy) {
            listKey = null;
            listed("error", "Kiosk Satellite is busy. Press Refresh to try again.");
        } catch (UnsupportedOperationException | LinkageError olderHost) {
            listKey = null;
            noHomeAssistant = true;
            listed("error", "Listing calendars needs Kiosk Satellite 2026.10.35 or later.");
        }
    }

    private void publish(Object result) {
        List<?> answer = result instanceof List ? (List<?>) result : null;
        List<String[]> calendars = answer != null && answer.size() == 2 && answer.get(1) instanceof Number ? parseCalendars(answer.get(0)) : null;
        if (calendars == null) {
            listed("error", "Home Assistant sent the calendars in a form this plugin cannot read.");
            return;
        }
        String[] ids = new String[calendars.size()];
        String[] labels = new String[calendars.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = calendars.get(i)[0];
            labels[i] = calendars.get(i)[1];
        }
        try {
            host.setSettingChoices(CALENDAR_CHOICES, ids, labels);
        } catch (IllegalArgumentException refused) {
            // KS checks the list again. A refusal must not escape onEvent, which would end the plugin.
            listed("error", "Kiosk Satellite refused the calendar list: " + refused.getMessage());
            return;
        }
        int total = ((Number) answer.get(1)).intValue();
        if (ids.length < total) listed("success", "Listed " + ids.length + " of " + total + " calendars. The rest do not fit in Kiosk Satellite's limits.");
        else listed("success", ids.length == 0 ? "Home Assistant has no calendars." : ids.length == 1 ? "Found 1 calendar." : "Found " + ids.length + " calendars.");
    }

    /** Ends the listing: one answer is all it needs. Reports on the Refresh run waiting, if any. */
    private void listed(String state, String message) {
        if (listKey != null) host.haUnsubscribe(listKey);
        listKey = null;
        if (listRun != null) host.setupResult(listRun, state, message);
        listRun = null;
    }

    /** The template's [[entity_id, name], ...], calendars only, within KS's choice limits: 200, IDs of 512 characters, labels of 80. Null if it is not a list. */
    static List<String[]> parseCalendars(Object result) {
        if (!(result instanceof List)) return null;
        List<String[]> out = new ArrayList<>();
        for (Object row : (List<?>) result) {
            if (!(row instanceof List) || ((List<?>) row).size() != 2) continue;
            Object id = ((List<?>) row).get(0);
            Object name = ((List<?>) row).get(1);
            if (!(id instanceof String) || !((String) id).startsWith("calendar.") || ((String) id).length() > 512 || out.size() == 200) continue;
            String label = name instanceof String && !((String) name).trim().isEmpty() ? ((String) name).trim() : (String) id;
            out.add(new String[] {(String) id, label.length() > 80 ? label.substring(0, 79) + "…" : label});
        }
        return out;
    }

    @Override public synchronized void stop() {
        // KS revokes the host, its subscriptions and the overlay before calling stop.
        alive = false;
        host = null;
        kioskWatchGeneration++;
    }

    /**
     * The 10-minute refresh runs only while the card can show: subscribe and read once when it appears, unsubscribe
     * when it goes. A subscribe KS turned away as busy is tried again, without another read, once the reads are back.
     */
    private void follow(boolean now) {
        if (noHomeAssistant) return;
        if (now == visible) {
            if (now && !following && pending == 0) subscribe();
            return;
        }
        visible = now;
        if (now) {
            subscribe();
            fetch(false);
        } else if (following) {
            following = false;
            host.haUnsubscribe(REFRESH);
        }
    }

    private void subscribe() {
        Map<String, Object> trigger = new HashMap<>();
        trigger.put("platform", "time_pattern");
        trigger.put("minutes", "/10");
        Map<String, Object> message = new HashMap<>();
        message.put("type", "subscribe_trigger");
        message.put("trigger", trigger);
        final int attempt = ++subscribeAttempt;
        try {
            // HA only lets admin users subscribe to triggers, so a refusal must show, not hide.
            host.haSubscribe(REFRESH, message, on(host, (ok, data, error) -> {
                if (attempt != subscribeAttempt) return;
                refreshError = ok ? null : error;
                report();
            }));
            following = true;
        } catch (IllegalStateException busy) {
            // Over KS's shared limit of 8 pending requests or 20 a second. follow tries again when reads come back,
            // but if KS turned those away too nothing comes back, so the status must say the refresh stopped.
            refreshError = "Kiosk Satellite was busy";
        } catch (UnsupportedOperationException | LinkageError olderHost) {
            noHomeAssistant = true;
        }
    }

    /** One calendar.get_events per calendar, so a calendar too big for KS's 32 KB answer limit only costs itself. */
    private void fetch(boolean required) {
        fetch(required, false, false);
    }

    /**
     * retrying: this is the one retry of a batch KS turned partly away, so its own refusals wait for the next refresh.
     * missingOnly: only the missing calendars that are due. A required read (start, settings) reads them all.
     */
    private void fetch(boolean required, boolean retrying, boolean missingOnly) {
        final PluginHost sent = host;
        if (!alive || host == null || noHomeAssistant) {
            report();
            return;
        }
        // KS allows 8 pending requests, so a second read waits instead of overlapping the first.
        if (pending > 0) {
            fetchAgainMissingOnly = (!fetchAgain || fetchAgainMissingOnly) && missingOnly;
            fetchAgain = true;
            fetchAgainRequired |= required;
            busyRetry &= retrying; // a new request gets its own retry, not the last batch's spent one
            return;
        }
        // The end from its own date, as in Agenda.Window.covers: where daylight saving skips midnight the day starts at
        // 01:00, and a read running an hour past the window could pull in an event too big for KS's 32 KB answer.
        ZoneId zone = clock().getZone();
        LocalDate today = LocalDate.now(clock());
        ZonedDateTime from = today.atStartOfDay(zone);
        ZonedDateTime to = today.plusDays(settings.days).atStartOfDay(zone);
        final Agenda.Window window = new Agenda.Window(from.toInstant(), to.toInstant());
        boolean refused = false;
        for (final String calendar : calendars().keySet()) {
            long[] gone = missing.get(calendar);
            if (missingOnly && gone == null || gone != null && !required && !due(gone)) continue;
            try {
                host.haCall(getEvents(calendar, from, to), on(sent, (ok, data, error) -> {
                    pending--;
                    // A calendar removed while its read was out stays out.
                    if (calendars().containsKey(calendar)) {
                        if (ok) {
                            fetched.put(calendar, parseResponse(data, calendar));
                            readWindows.put(calendar, window);
                            errors.remove(calendar);
                            missing.remove(calendar);
                        } else if (error != null && (error.contains("did not match any entities") || error.startsWith("service_not_found"))) {
                            missing(sent, calendar);
                        } else {
                            errors.put(calendar, error);
                            missing.remove(calendar); // a later miss starts at 30 s again
                        }
                        merge();
                        refresh();
                    }
                    if (pending == 0 && fetchAgain) {
                        // A read the card asked for is dropped once it is hidden; one settings asked for still runs.
                        boolean settingsRead = fetchAgainRequired, busy = busyRetry, onlyMissing = fetchAgainMissingOnly;
                        fetchAgain = false;
                        fetchAgainRequired = false;
                        fetchAgainMissingOnly = false;
                        busyRetry = false; // dropped with the read if the card went
                        if (settingsRead || visible) fetch(settingsRead, busy, onlyMissing);
                        else waitForShow();
                    }
                }));
                pending++;
            } catch (UnsupportedOperationException | LinkageError olderHost) {
                noHomeAssistant = true;
                break;
            } catch (IllegalStateException busy) {
                // A missing calendar keeps its wait but is due now, so the busy retry or the next refresh reads it, as the status says.
                if (gone != null) gone[0] = clock().millis();
                errors.put(calendar, "busy, trying again at the next refresh");
                refused = true;
            }
        }
        if (refused && pending > 0 && !retrying) {
            // With reads out, again once they are back rather than at the next refresh. Once only, so a KS that
            // stays full cannot keep the plugin reading back to back.
            fetchAgainMissingOnly = (!fetchAgain || fetchAgainMissingOnly) && missingOnly;
            fetchAgain = true;
            fetchAgainRequired |= required;
            busyRetry = true;
        }
        // A batch that starts, or that KS turned away whole, can change what the card may say, and no answer may come.
        refresh();
    }

    /**
     * HA has no usable entity for the calendar (or, just after it starts, no calendar actions yet): before an integration loads it, while it is
     * unavailable, or once it is deleted. Its events stay on the card, and it is read again in 30 s, then 1, 2, 4 and
     * 8 min, then hourly, not at every refresh. A Home Assistant reconnect, or a change of calendars or days, reads it at once.
     */
    private void missing(PluginHost sent, String calendar) {
        long[] last = missing.get(calendar);
        // A read before the wait was up (settings, a new kiosk calendar) keeps the wait rather than climbing.
        long delay = last == null ? 30_000 : !due(last) ? last[1] : last[1] < 480_000 ? last[1] * 2 : 3_600_000;
        missing.put(calendar, new long[] {clock().millis() + delay, delay});
        errors.put(calendar, "not available in Home Assistant, trying again in "
            + (delay < 60_000 ? delay / 1000 + " s" : delay < 3_600_000 ? delay / 60_000 + " min" : "1 h"));
        queueMissing(sent);
    }

    /** Due a second early, or when the clock stepped back past its whole wait. */
    private boolean due(long[] gone) {
        long now = clock().millis();
        return now >= gone[0] - 1_000 || gone[0] - now > gone[1];
    }

    /**
     * One retry, timed for the earliest missing calendar not yet due, unless an earlier one is armed: that one re-arms
     * when it runs. Those due already are read with the next batch or show.
     */
    private void queueMissing(final PluginHost sent) {
        long now = clock().millis(), next = Long.MAX_VALUE;
        for (long[] gone : missing.values()) if (!due(gone)) next = Math.min(next, gone[0]);
        // One armed for a time already past by the clock is stale (the device slept or the clock jumped): it must not hold the rest back.
        if (next == Long.MAX_VALUE || missingQueuedAt > now && missingQueuedAt <= next) return;
        missingQueuedAt = next;
        final int token = ++missingToken;
        after(sent, () -> {
            if (token != missingToken) return;
            missingQueuedAt = Long.MAX_VALUE;
            queueMissing(sent); // first, so a throw below cannot end the chain; fetch below only touches entries already due
            if (visible) fetch(false, false, true);
            else waitForShow();
        }, next - now);
    }

    /** Hidden, nothing reads now: the missing calendars due are read when the card next shows, and the status says so. */
    private void waitForShow() {
        boolean any = false;
        for (Map.Entry<String, long[]> gone : missing.entrySet()) {
            if (!due(gone.getValue())) continue;
            errors.put(gone.getKey(), "not available in Home Assistant, trying again when the agenda shows");
            any = true;
        }
        if (any) report();
    }

    static Map<String, Object> getEvents(String calendar, ZonedDateTime from, ZonedDateTime to) {
        Map<String, Object> data = new HashMap<>();
        data.put("start_date_time", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(from));
        data.put("end_date_time", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(to));
        Map<String, Object> message = new HashMap<>();
        message.put("type", "call_service");
        message.put("domain", "calendar");
        message.put("service", "get_events");
        message.put("target", Collections.singletonMap("entity_id", calendar));
        message.put("service_data", data);
        message.put("return_response", true);
        return message;
    }

    /** A call_service result: {context, response: {calendar.x: {events: [...]}}}. */
    static List<AgendaEvent> parseResponse(Object data, String calendar) {
        Object response = data instanceof Map ? ((Map<?, ?>) data).get("response") : null;
        Object forCalendar = response instanceof Map ? ((Map<?, ?>) response).get(calendar) : null;
        Object raw = forCalendar instanceof Map ? ((Map<?, ?>) forCalendar).get("events") : null;
        if (!(raw instanceof List)) return Collections.emptyList();
        ZoneId zone = ZoneId.systemDefault();
        List<AgendaEvent> parsed = new ArrayList<>();
        // No cap here: finished events come first, and KS's 32 KB answer limit already bounds the list.
        for (Object item : (List<?>) raw) {
            AgendaEvent event = AgendaEvent.parse(item, zone, calendar);
            if (event != null) parsed.add(event);
        }
        return parsed;
    }

    /** Keep the full answers in fetched, so editing filters can restore events without another read. */
    private void merge() {
        List<AgendaEvent> all = new ArrayList<>();
        for (Map.Entry<String, AgendaSettings.Style> calendar : calendars().entrySet()) {
            List<AgendaEvent> found = fetched.get(calendar.getKey());
            if (found != null) for (AgendaEvent event : found) {
                if (!calendar.getValue().hides(event.summary)) all.add(event);
            }
        }
        events = Collections.unmodifiableList(all);
    }

    static OverlaySpec spec(AgendaSettings settings) {
        // Over the screensaver like the voice overlay, and Back leaves it alone. Visual only, so a tap still wakes the
        // kiosk, unless a tap on the card opens something.
        OverlaySpec spec = OverlaySpec.at(settings.anchor).onTop(true).touchable(settings.tapCommand != null).closeOnBack(false);
        // From the top left with no inset, the offset is the card's position.
        if (settings.custom) return spec.offset(settings.x, settings.y);
        return spec.inset(Math.round(24 * settings.scale / 100f));
    }

    private void refresh() {
        if (!alive || host == null) return;
        // Hidden faces and Now Playing need no card or refresh; Show preview still does.
        boolean showing = Boolean.TRUE.equals(saverActive) && !cleared && !awaitingAlarm && !alarmActive && !held || previewing;
        follow(showing);
        // The empty message needs an answer from every calendar, none failed, covering the window shown now. The card
        // checks the coverage again each minute, since midnight moves the window before any refresh runs.
        Agenda.Window covered = settings.emptyMessage == null ? null : covered();
        String empty = covered != null && covered.covers(ZonedDateTime.now(clock()), settings.days) ? settings.emptyMessage : null;
        boolean wanted = showing && (!events.isEmpty() || empty != null);
        // The kiosk can change a calendar's color or name with no settings change.
        Map<String, AgendaSettings.Style> calendars = calendars();
        try {
            if (wanted && (!shown || !events.equals(shownEvents) || !settings.equals(shownSettings) || !calendars.equals(shownCalendars)
                    || !Objects.equals(empty, shownEmpty) || !Objects.equals(covered, shownCovered) || !Arrays.equals(night, shownNight))) {
                host.showOverlay(OVERLAY, spec(settings), new AgendaCard(events, settings, calendars, empty, covered, night, tap(settings)));
                shown = true;
                shownCalendars = calendars;
                shownEvents = events;
                shownSettings = settings;
                shownEmpty = empty;
                shownCovered = covered;
                shownNight = night;
            } else if (!wanted && shown) {
                host.hideOverlay(OVERLAY);
                shown = false;
            }
        } catch (UnsupportedOperationException | LinkageError olderHost) {
            // Apps before native overlays either refuse the call or, up to 2026.10.12, lack the
            // OverlaySpec class and showOverlay method entirely (NoClassDefFoundError, NoSuchMethodError).
            host.status("This Kiosk Satellite version has no native overlays. Update the app to a release after 2026.10.12.", true);
            return;
        } catch (IllegalStateException rateLimited) {
            // A rejected redraw must not leave newly excluded private events on the old card.
            if (shown && !events.containsAll(shownEvents)) {
                host.hideOverlay(OVERLAY);
                shown = false;
                report();
            }
            // Over eight shows a second. The next screensaver or calendar change retries with current data.
            return;
        }
        report();
    }

    /** What a tap on the card runs: Kiosk Satellite's calendar or a launcher app, or null so the tap wakes the kiosk. */
    private Runnable tap(AgendaSettings settings) {
        if (settings.tapCommand == null) return null;
        final PluginHost tapHost = host;
        final String command = settings.tapCommand;
        final Map<String, Object> arguments = settings.tapPackage.isEmpty()
            ? Collections.<String, Object>emptyMap() : Collections.<String, Object>singletonMap("package", settings.tapPackage);
        return () -> {
            // The card's click runs on the main thread, where an exception would end the app.
            try {
                tapHost.executeCommand(command, arguments, on(tapHost, (ok, data, error) -> {
                    if (ok) return;
                    tapHost.status("launchApp".equals(command)
                        ? "Could not open the app: " + error + ". Opening apps needs Kiosk Satellite 2026.10.39 or later."
                        : "Could not open the calendar: " + error + ".", true);
                }));
            } catch (RuntimeException refused) {
                // Over KS's command limits, or the session ended: this tap does nothing.
            }
        };
    }

    /** Lists the apps a plugin may open in the App picker, the ones under Settings > App Launcher > Apps. */
    private void listApps(String request) {
        if (!alive || host == null) return;
        // The settings page opening joins a listing on its way without dropping the Refresh run waiting on it.
        if (request != null || !appListing) appRun = request;
        if (appListing) return;
        final int attempt = ++appAttempt;
        appListing = true;
        try {
            host.executeCommand("getLauncherApps", Collections.<String, Object>emptyMap(), on(host, (ok, data, error) -> {
                if (!alive || attempt != appAttempt) return;
                appListing = false;
                String run = appRun;
                appRun = null;
                if (!ok) {
                    if (run != null) host.setupResult(run, "error", "Kiosk Satellite could not list its apps: " + error + ". Opening apps needs Kiosk Satellite 2026.10.39 or later.");
                    return;
                }
                List<String[]> apps = parseApps(data);
                String[] ids = new String[apps.size()];
                String[] labels = new String[apps.size()];
                for (int i = 0; i < ids.length; i++) {
                    ids[i] = apps.get(i)[0];
                    labels[i] = apps.get(i)[1];
                }
                try {
                    host.setSettingChoices(APP_CHOICES, ids, labels);
                } catch (IllegalArgumentException refused) {
                    if (run != null) host.setupResult(run, "error", "Kiosk Satellite refused the app list: " + refused.getMessage());
                    return;
                }
                if (run != null) host.setupResult(run, "success", ids.length == 0 ? "No apps to open. Add them under Settings > App Launcher > Apps."
                    : ids.length == 1 ? "Found 1 app." : "Found " + ids.length + " apps.");
            }));
        } catch (IllegalStateException busy) {
            appListing = false;
            if (appRun != null) host.setupResult(appRun, "error", "Kiosk Satellite is busy. Press Refresh to try again.");
            appRun = null;
        }
    }

    /** getLauncherApps' [{package, label}, ...], within KS's choice limits: 200 unique IDs of 512 characters, labels of 80. */
    static List<String[]> parseApps(Object data) {
        List<String[]> out = new ArrayList<>();
        if (!(data instanceof List)) return out;
        Set<String> seen = new HashSet<>();
        for (Object item : (List<?>) data) {
            if (!(item instanceof Map) || out.size() == 200) continue;
            Object app = ((Map<?, ?>) item).get("package");
            Object name = ((Map<?, ?>) item).get("label");
            if (!(app instanceof String) || ((String) app).isEmpty() || ((String) app).length() > 512 || !seen.add((String) app)) continue;
            String label = name instanceof String && !((String) name).trim().isEmpty() ? ((String) name).trim() : (String) app;
            out.add(new String[] {(String) app, label.length() > 80 ? label.substring(0, 79) + "…" : label});
        }
        return out;
    }

    /** The span every calendar's latest answer covers, or null while one has none or one failed. */
    private Agenda.Window covered() {
        Set<String> calendars = calendars().keySet();
        if (!errors.isEmpty() || calendars.isEmpty()) return null;
        Instant from = Instant.MIN;
        Instant until = Instant.MAX;
        for (String calendar : calendars) {
            Agenda.Window read = readWindows.get(calendar);
            if (read == null) return null;
            if (read.from.isAfter(from)) from = read.from;
            if (read.until.isBefore(until)) until = read.until;
        }
        return new Agenda.Window(from, until);
    }

    /** Looked up on each use, so a time zone change takes effect at once. */
    private Clock clock() {
        return clock != null ? clock : Clock.systemDefaultZone();
    }

    private void report() {
        if (host == null) return;
        boolean fromKiosk = settings.kioskCalendars && !kioskUnsupported;
        int calendars = calendars().size();
        if (noHomeAssistant) {
            host.status("Reading calendars needs Kiosk Satellite 2026.10.25 or later.", true);
        } else if (fromKiosk && kiosk == null) {
            host.status("Reading the kiosk's calendars…", false);
        } else if (fromKiosk && calendars == 0) {
            host.status("Kiosk Satellite shows no calendars. Turn one on or show its chip under Settings > Calendar.", false);
        } else if (calendars == 0) {
            host.status(note() + "Add a calendar in Settings.", true);
        } else if (refreshError != null) {
            host.status(note() + "Auto-refresh stopped: " + refreshError + ". Events update only when the screensaver or preview starts or a calendar setting changes.", true);
        } else if (!errors.isEmpty()) {
            StringBuilder text = new StringBuilder();
            for (Map.Entry<String, String> error : errors.entrySet()) {
                if (text.length() > 0) text.append(' ');
                boolean tooLarge = error.getValue() != null && error.getValue().startsWith("too_large");
                text.append(error.getKey()).append(tooLarge ? " has more event detail than fits. Lower Days ahead." : ": " + error.getValue() + ".");
            }
            host.status(note() + text, true);
        } else if (awaitingAlarm && Boolean.TRUE.equals(saverActive) && !previewing) {
            host.status(note() + "Waiting for Kiosk Satellite to report its alarm state.", false);
        } else if (fetched.isEmpty()) {
            host.status(note() + "Reading calendars.", false);
        } else {
            String count = events.size() == 1 ? "1 event" : events.size() + " events";
            String from = fromKiosk && kioskTotal > calendars ? calendars + " of " + kioskTotal + " calendars" : calendars + (calendars == 1 ? " calendar" : " calendars");
            host.status(note() + count + " from " + from + (fromKiosk ? " from Kiosk Satellite. " : ". ")
                + (shown ? "Showing." : "Shows with the screensaver."), false);
        }
    }

    /** Leads the status while the kiosk's calendars were asked for on a KS that has none. */
    private String note() {
        return settings.kioskCalendars && kioskUnsupported
            ? "The kiosk's calendars need Kiosk Satellite after 2026.12.16; showing the calendars chosen below. " : "";
    }
}
