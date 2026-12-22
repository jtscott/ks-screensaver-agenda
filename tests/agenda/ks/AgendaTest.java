// SPDX-License-Identifier: Apache-2.0
package agenda.ks;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;

/** Parsing, agenda rules and the show/hide lifecycle. Drawing the card needs a device. */
public final class AgendaTest {
    static final ZoneId ZONE = ZoneId.of("America/Denver");

    static final class Host implements PluginHost {
        final Set<String> subscriptions = new LinkedHashSet<>();
        final List<String> calls = new ArrayList<>();
        OverlaySpec spec;
        OverlayFactory factory;
        CommandCallback pendingRead, appearanceRead;
        CommandCallback alarmRead;
        boolean alarmSupported, alarmBusy, enforceStartupBudget;
        boolean older;
        /** Plays KS 2026.10.39 and older, which ignore minAppVersion and refuse an event they do not know. */
        boolean noAppearance;
        /** Turns the screensaver read away the way KS does over its request limit. */
        boolean saverBusy;
        boolean missingClass;
        boolean showBusy;
        String status;
        boolean statusError;
        /** Every KS command after the startup screensaver read, as "command {arguments}", and the latest callback per command. */
        final List<String> commands = new ArrayList<>();
        final Map<String, CommandCallback> commandCallbacks = new HashMap<>();
        /** Turns commands away the way KS does over its limits: it throws. */
        boolean commandsBusy;
        int pendingRequests;
        CommandCallback request(CommandCallback callback) {
            if (!enforceStartupBudget) return callback;
            if (pendingRequests == 8) throw new IllegalStateException("too_many_pending");
            pendingRequests++;
            return (ok, data, error) -> {
                try { callback.onResult(ok, data, error); }
                finally { pendingRequests--; }
            };
        }
        /** Every command sent, by name, in order. */
        final List<String> sent = new ArrayList<>();
        public void executeCommand(String command, Map<String, Object> arguments, CommandCallback callback) {
            if (command.equals("getAlarmState")) {
                if (!alarmBusy) sent.add(command);
                assert subscriptions.contains("alarm.state");
                if (alarmBusy) throw new IllegalStateException("too_many_pending");
                alarmRead = request(callback);
                return;
            }
            if (command.equals("isScreensaverActive")) {
                if (saverBusy) throw new IllegalStateException("At most 8 KS commands may be pending");
                pendingRead = request(callback);
                return;
            }
            if (command.equals("getScreensaverAppearance")) {
                assert subscriptions.contains("screensaver.appearance") : "subscribe first, then read";
                appearanceRead = request(callback);
                return;
            }
            if (commandsBusy) throw new IllegalStateException("At most 8 KS commands may be pending");
            sent.add(command);
            if (command.equals("getCalendars")) assert subscriptions.contains("calendars.state") : "subscribe first, then read";
            commandCallbacks.put(command, request(callback));
            commands.add(command + " " + arguments);
        }
        /** The pending get_events callback per calendar, in call order. */
        final Map<String, CommandCallback> haCalls = new LinkedHashMap<>();
        final Set<String> haSubscriptions = new LinkedHashSet<>();
        CommandCallback subscribed;
        /** The end_date_time of the latest get_events. */
        String lastEnd;
        boolean noHa;
        /** Turn subscribes or calls away the way KS does over its shared request limits. */
        boolean subscribeBusy, callBusy;
        public void haCall(Map<String, Object> message, CommandCallback callback) {
            if (noHa) throw new UnsupportedOperationException("Home Assistant access is unavailable");
            if (callBusy) throw new IllegalStateException("too_many_pending");
            assert "call_service".equals(message.get("type")) && "get_events".equals(message.get("service")) && Boolean.TRUE.equals(message.get("return_response"));
            Map<?, ?> data = (Map<?, ?>) message.get("service_data");
            // Midnight, or 01:00 where daylight saving skips midnight.
            assert ((String) data.get("start_date_time")).matches("\\d{4}-\\d{2}-\\d{2}T0[01]:00:00(Z|[-+]\\d{2}:\\d{2})") : data;
            lastEnd = (String) data.get("end_date_time");
            String calendar = (String) ((Map<?, ?>) message.get("target")).get("entity_id");
            assert !haCalls.containsKey(calendar) : "a second read of " + calendar + " while one is out";
            // KS's limit. haCall and executeCommand share it; the screensaver read and the subscription are answered by then.
            if (haCalls.size() >= 8) throw new IllegalStateException("too_many_pending");
            haCalls.put(calendar, request(callback));
        }
        public void haSubscribe(String key, Map<String, Object> message, CommandCallback callback) {
            if (noHa) throw new UnsupportedOperationException("Home Assistant access is unavailable");
            boolean list = key.startsWith(AgendaPlugin.LIST);
            assert list ? "render_template".equals(message.get("type")) : "subscribe_trigger".equals(message.get("type"));
            if (subscribeBusy) throw new IllegalStateException("too_many_pending");
            boolean added = haSubscriptions.add(key);
            assert added : "Subscription " + key + " is already active";
            if (list) {
                listed = callback;
                listKey = key;
            }
            else subscribed = request(callback);
        }
        CommandCallback listed;
        /** The key of the latest calendar listing; each attempt has its own. */
        String listKey;
        boolean listing() {
            for (String key : haSubscriptions) if (key.startsWith(AgendaPlugin.LIST)) return true;
            return false;
        }
        String choicesKey;
        String[] choiceIds;
        String[] choiceLabels;
        final List<String> results = new ArrayList<>();
        public void setSettingChoices(String key, String[] ids, String[] labels) {
            // KS's own checks, from PluginSetup: a refusal there throws into the plugin.
            if (ids.length > 200 || new HashSet<>(Arrays.asList(ids)).size() != ids.length) throw new IllegalArgumentException("Choices are at most 200 unique IDs");
            for (int i = 0; i < ids.length; i++) {
                if (ids[i].isEmpty() || ids[i].length() > 512 || labels[i].length() > 80) throw new IllegalArgumentException("Choice IDs are 1 to 512 characters, labels at most 80");
            }
            choicesKey = key;
            choiceIds = ids;
            choiceLabels = labels;
        }
        public boolean setupResult(String run, String state, String message) {
            results.add(run + " " + state + ": " + message);
            return true;
        }
        public void haUnsubscribe(String key) { haSubscriptions.remove(key); }
        /** KS 2026.12.16 and older, and 2026.12.27 and older: the kiosk's calendars, the active user. */
        boolean noCalendars, noUser;
        /** Turns the calendars.state subscribe away as busy this many more times. */
        int calendarsBusy, userBusy;
        public void subscribe(String event) {
            if (event.equals("calendars.state") && noCalendars) throw new IllegalArgumentException("Unknown event: " + event);
            if (event.equals("calendars.state") && calendarsBusy > 0 && calendarsBusy-- > 0) throw new IllegalStateException("too_many_pending");
            if (event.equals("user.state") && noUser) throw new IllegalArgumentException("Unknown event: " + event);
            if (event.equals("user.state") && userBusy > 0 && userBusy-- > 0) throw new IllegalStateException("too_many_pending");
            if (event.equals("alarm.state") && !alarmSupported) throw new IllegalArgumentException("Unknown event");
            if (noAppearance && event.equals("screensaver.appearance")) throw new IllegalArgumentException("Unknown event: " + event);
            subscriptions.add(event);
        }
        public void unsubscribe(String event) { subscriptions.remove(event); }
        public void showOverlay(String key, OverlaySpec spec, OverlayFactory factory) {
            if (showBusy) throw new IllegalStateException("Overlay show rate exceeded");
            if (older) throw new UnsupportedOperationException("Native overlays are unavailable");
            if (missingClass) throw new NoClassDefFoundError("Failed resolution of: Lme/jxl/kiosk/plugins/OverlaySpec;");
            assert key.equals(AgendaPlugin.OVERLAY) && factory != null;
            this.spec = spec;
            this.factory = factory;
            calls.add("show");
        }
        public void hideOverlay(String key) { calls.add("hide"); }
        public void showWindow(String title, String message, String button) {}
        public void hideWindow() {}
        public void log(String message) {}
        public void status(String message, boolean error) { status = message; statusError = error; }
    }

    /** The bytes one code point takes in utf8.encode(jsonEncode(...)), as Dart's JSON encoder escapes it. */
    static int dartJsonBytes(int codePoint) {
        if (codePoint == '"' || codePoint == '\\' || codePoint == '\b' || codePoint == '\t' || codePoint == '\n' || codePoint == '\f' || codePoint == '\r') return 2;
        if (codePoint < 0x20) return 6; // \u000b and the like
        return codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
    }

    static Map<String, Object> event(String summary, String start, String end) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("summary", summary);
        e.put("start", start);
        e.put("end", end);
        return e;
    }

    static Map<String, Object> settings(Object... pairs) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
        return map;
    }

    /** One calendar with no name, icon or color set. */
    static Map<String, Object> family() {
        return settings("calendars", Collections.<Object>singletonList(settings("calendar", "calendar.family")));
    }

    static final ZonedDateTime NOW = ZonedDateTime.of(2026, 10, 8, 10, 0, 0, 0, ZONE); // a Thursday

    /** Each day as "# Thu 8 OCT (Today)" followed by its events as "title | time | relative". */
    static List<String> rows(List<AgendaEvent> events, AgendaSettings s) {
        List<String> out = new ArrayList<>();
        for (Agenda.Day day : Agenda.days(events, NOW, s, Locale.US)) {
            out.add("# " + day.weekday + " " + day.dayOfMonth + " " + day.month + " (" + day.heading + ")");
            for (Agenda.Item item : day.items) out.add(item.toString());
        }
        return out;
    }

    /** A get_events call_service result for one calendar. */
    static Map<String, Object> answer(String calendar, Map<String, Object>... raw) {
        Map<String, Object> events = new HashMap<>();
        events.put("events", Arrays.asList((Object[]) raw));
        Map<String, Object> result = new HashMap<>();
        result.put("response", Collections.singletonMap(calendar, events));
        return result;
    }

    static List<AgendaEvent> parse(Map<String, Object>... raw) {
        return AgendaPlugin.parseResponse(answer("calendar.family", raw), "calendar.family");
    }

    public static void main(String[] args) {
        missingCalendar();
        kioskAlarms();
        kioskCalendars();
        eventFilters();
        // Parsing keeps good events, skips unusable ones and names untitled ones.
        Map<String, Object> noTitle = event(null, "2026-10-08T12:00:00-06:00", "2026-10-08T13:00:00-06:00");
        List<AgendaEvent> parsed = parse(event("Dentist", "2026-10-08T15:00:00-06:00", "2026-10-08T16:00:00-06:00"),
            event("Bad", "not a date", "x"), noTitle, event("Holiday", "2026-10-12", "2026-10-13"));
        assert parsed.size() == 3 : parsed.size();
        assert parsed.get(1).summary.equals("(No title)");
        assert parsed.get(2).allDay && parsed.get(2).startDate.toString().equals("2026-10-12");
        assert parsed.get(0).calendar.equals("calendar.family");
        // A busy calendar's finished events never crowd out what is still to come.
        List<Map<String, Object>> busyDay = new ArrayList<>();
        for (int i = 0; i < 60; i++) busyDay.add(event("Done " + i, "2026-10-08T07:00:00-06:00", "2026-10-08T07:30:00-06:00"));
        busyDay.add(event("Dentist", "2026-10-08T15:00:00-06:00", "2026-10-08T16:00:00-06:00"));
        @SuppressWarnings("unchecked") Map<String, Object>[] busyRaw = busyDay.toArray(new Map[0]);
        assert rows(parse(busyRaw), AgendaSettings.parse(new HashMap<String, Object>())).size() == 2 : "the dentist must show";
        assert AgendaPlugin.parseResponse(null, "calendar.x").isEmpty() && AgendaPlugin.parseResponse(answer("calendar.other"), "calendar.x").isEmpty();

        // Agenda rules at 10:00 on Thursday 8 October.
        Map<String, Object> located = event("Soccer", "2026-10-09T08:00:00-06:00", "2026-10-09T09:00:00-06:00");
        located.put("location", "City Park");
        List<AgendaEvent> week = parse(
            event("Ended", "2026-10-08T08:00:00-06:00", "2026-10-08T09:00:00-06:00"),
            event("Standup", "2026-10-08T09:30:00-06:00", "2026-10-08T10:30:00-06:00"),
            event("Dentist", "2026-10-08T15:00:00-06:00", "2026-10-08T16:00:00-06:00"),
            event("Trip", "2026-10-07", "2026-10-09"),
            event("Garbage", "2026-10-08", "2026-10-09"),
            located,
            event("Party", "2026-10-10T19:00:00-06:00", "2026-10-10T22:00:00-06:00"),
            event("Too far", "2026-10-11T09:00:00-06:00", "2026-10-11T10:00:00-06:00"));
        AgendaSettings defaults = AgendaSettings.parse(new HashMap<String, Object>());
        assert rows(week, defaults).equals(Arrays.asList(
            "# Thu 8 OCT (Today)", "Garbage | All day | ", "Trip | All day | ", "Standup | 9:30 AM - 10:30 AM | now", "Dentist | 3:00 PM - 4:00 PM | in 5 hours",
            "# Fri 9 OCT (Tomorrow)", "Soccer | 8:00 AM - 9:00 AM | tomorrow")) : rows(week, defaults);

        AgendaSettings wide = AgendaSettings.parse(settings("maxEvents", 10.0, "days", 3.0, "clock", "24-hour", "endTime", false));
        List<String> all = rows(week, wide);
        assert all.contains("Soccer | 08:00 | tomorrow") : all;
        assert all.contains("# Sat 10 OCT (Sat, Oct 10)") && all.contains("Party | 19:00 | in 2 days") : all;
        assert !all.toString().contains("Too far") && !all.toString().contains("Ended") : all;
        assert Agenda.days(week, NOW, wide, Locale.US).get(1).items.get(0).location.equals("City Park");
        assert rows(week, AgendaSettings.parse(settings("days", 1, "maxEvents", 2))).equals(Arrays.asList("# Thu 8 OCT (Today)", "Garbage | All day | ", "Trip | All day | "));
        assert rows(Collections.<AgendaEvent>emptyList(), defaults).isEmpty();

        // The countdown: minutes under an hour, whole hours today, then days.
        List<AgendaEvent> soon = parse(event("Soon", "2026-10-08T10:30:00-06:00", "2026-10-08T11:00:00-06:00"),
            event("Hour", "2026-10-08T11:00:00-06:00", "2026-10-08T12:00:00-06:00"),
            event("Long weekend", "2026-10-09", "2026-10-12"));
        assert rows(soon, defaults).equals(Arrays.asList(
            "# Thu 8 OCT (Today)", "Soon | 10:30 AM - 11:00 AM | in 30 minutes", "Hour | 11:00 AM - 12:00 PM | in 1 hour",
            "# Fri 9 OCT (Tomorrow)", "Long weekend | All day | tomorrow")) : rows(soon, defaults);

        // Every Position maps to its anchor, and an unknown one falls back to the top left.
        String[][] positions = {
            {"Top left", OverlaySpec.TOP_LEFT}, {"Top middle", OverlaySpec.TOP}, {"Top right", OverlaySpec.TOP_RIGHT},
            {"Left middle", OverlaySpec.LEFT}, {"Center", OverlaySpec.CENTER}, {"Right middle", OverlaySpec.RIGHT},
            {"Bottom left", OverlaySpec.BOTTOM_LEFT}, {"Bottom middle", OverlaySpec.BOTTOM}, {"Bottom right", OverlaySpec.BOTTOM_RIGHT},
            {"Custom", OverlaySpec.TOP_LEFT}, {"Sideways", OverlaySpec.TOP_LEFT}};
        for (String[] position : positions) {
            String anchor = AgendaSettings.parse(settings("corner", position[0])).anchor;
            assert anchor.equals(position[1]) : position[0] + " -> " + anchor;
        }
        // Custom places the card exactly, x and y dp from the top left with no inset; the others keep their margin.
        OverlaySpec custom = AgendaPlugin.spec(AgendaSettings.parse(settings("corner", "Custom", "x", 40.0, "y", 180.0)));
        assert custom.anchor().equals(OverlaySpec.TOP_LEFT) && custom.offsetX() == 40 && custom.offsetY() == 180 && custom.inset() == 0;
        OverlaySpec clampedCustom = AgendaPlugin.spec(AgendaSettings.parse(settings("corner", "Custom", "x", -5, "y", 99999)));
        assert clampedCustom.offsetX() == 0 && clampedCustom.offsetY() == 4096;
        OverlaySpec corner = AgendaPlugin.spec(AgendaSettings.parse(settings("corner", "Top left", "x", 40.0, "y", 180.0, "scale", 150)));
        assert corner.offsetX() == 0 && corner.offsetY() == 0 && corner.insetLeft() == 36 && corner.insetTop() == 36 : "x and y only count for Custom";
        assert AgendaSettings.parse(settings("corner", "Center", "x", 40.0)).equals(AgendaSettings.parse(settings("corner", "Center", "x", 41.0))) : "hidden x does not redraw";
        assert !AgendaSettings.parse(settings("corner", "Custom", "x", 40.0)).equals(AgendaSettings.parse(settings("corner", "Custom", "x", 41.0)));

        // When there are no events: hide by default, a canned message as is, or a custom one; a blank custom one hides.
        assert defaults.emptyMessage == null;
        assert "All done for today".equals(AgendaSettings.parse(settings("whenEmpty", "All done for today")).emptyMessage);
        assert "Gone fishing".equals(AgendaSettings.parse(settings("whenEmpty", "Custom", "emptyMessage", " Gone fishing ")).emptyMessage);
        assert AgendaSettings.parse(settings("whenEmpty", "Custom", "emptyMessage", "  ")).emptyMessage == null;
        assert AgendaSettings.parse(settings("whenEmpty", "Hide the card", "emptyMessage", "Gone fishing")).emptyMessage == null;
        assert AgendaSettings.parse(settings("whenEmpty", "Nothing planned", "emptyMessage", "a"))
            .equals(AgendaSettings.parse(settings("whenEmpty", "Nothing planned", "emptyMessage", "b"))) : "a hidden message does not redraw";

        // Maximum width: none by default, kept within the manifest range, and part of the card, so a change redraws it.
        assert defaults.maxWidth == 0 && AgendaSettings.parse(settings("maxWidth", 360.0)).maxWidth == 360;
        assert AgendaSettings.parse(settings("maxWidth", -5)).maxWidth == 0 && AgendaSettings.parse(settings("maxWidth", 99999)).maxWidth == 4096;
        assert !AgendaSettings.parse(settings("maxWidth", 360.0)).equals(AgendaSettings.parse(settings("maxWidth", 420.0)));

        // When tapped: by default taps go through the card; the calendar or an app make it touchable and give it a command.
        assert defaults.tapCommand == null && !AgendaPlugin.spec(defaults).touchable();
        AgendaSettings toCalendar = AgendaSettings.parse(settings("tap", "Open Kiosk Satellite's calendar"));
        assert "openCalendar".equals(toCalendar.tapCommand) && toCalendar.tapPackage.isEmpty() && AgendaPlugin.spec(toCalendar).touchable();
        AgendaSettings toApp = AgendaSettings.parse(settings("tap", "Open an app", "app", "com.example.calendar"));
        assert "launchApp".equals(toApp.tapCommand) && toApp.tapPackage.equals("com.example.calendar");
        assert AgendaSettings.parse(settings("tap", "Open an app")).tapCommand == null : "no app picked, nothing to open";
        assert AgendaSettings.parse(settings("tap", "Open Kiosk Satellite's calendar", "app", "a"))
            .equals(AgendaSettings.parse(settings("tap", "Open Kiosk Satellite's calendar", "app", "b"))) : "a hidden app does not redraw";

        // Settings clamp to the manifest ranges and map corners.
        AgendaSettings clamped = AgendaSettings.parse(settings("days", 40, "maxEvents", 0, "scale", 500, "corner", "Bottom right"));
        assert clamped.days == 7 && clamped.maxEvents == 1 && clamped.scale == 200 && clamped.anchor.equals(OverlaySpec.BOTTOM_RIGHT);
        assert defaults.calendars.isEmpty() && defaults.anchor.equals(OverlaySpec.TOP_LEFT);
        AgendaSettings.Style family = AgendaSettings.parse(family()).calendars.get("calendar.family");
        assert family.color.equals("#4FA3E0") && family.name.isEmpty() && family.icon.isEmpty();
        List<Object> rows = new ArrayList<>();
        rows.add(settings("calendar", "calendar.a", "color", "#FF0000", "name", " Alice ", "icon", "mdi:account"));
        rows.add(settings("calendar", "", "color", "#00FF00"));
        rows.add(settings("calendar", "calendar.a", "color", "#0000FF"));
        for (int i = 0; i < 10; i++) rows.add(settings("calendar", "calendar.n" + i, "color", "#123456"));
        AgendaSettings many = AgendaSettings.parse(settings("calendars", rows));
        AgendaSettings.Style alice = many.calendars.get("calendar.a");
        assert many.calendars.size() == AgendaSettings.MAX_CALENDARS && alice.color.equals("#FF0000") && alice.name.equals("Alice") && alice.icon.equals("mdi:account");
        assert AgendaSettings.parse(settings("calendars", new ArrayList<Object>())).calendars.isEmpty();
        assert defaults.dateColumn && defaults.accentBar && defaults.endTime && defaults.timeIcon && defaults.relativeTime && defaults.titleLines == 2;
        AgendaSettings plain = AgendaSettings.parse(settings("dateColumn", false, "accentBar", false, "titleLines", 9));
        assert !plain.dateColumn && !plain.accentBar && plain.titleLines == 3;
        assert defaults.dateAlign.equals("Center") && AgendaSettings.parse(settings("dateAlign", "Right")).dateAlign.equals("Right");
        assert AgendaSettings.parse(settings("dateAlign", "Sideways")).dateAlign.equals("Center");
        assert defaults.titleSize == 12 && defaults.daySize == 34 && defaults.eventSize == 17 && defaults.relativeSize == 14;
        AgendaSettings sized = AgendaSettings.parse(settings("eventSize", 22.0, "daySize", 200, "detailSize", 1));
        assert sized.eventSize == 22 && sized.daySize == 60 && sized.detailSize == 8;
        assert sized.equals(AgendaSettings.parse(settings("eventSize", 22.0, "daySize", 200, "detailSize", 1))) && !sized.equals(defaults);

        // Lifecycle: it reads the calendar and shows nothing, nor refreshes, until the screensaver runs.
        Host host = new Host();
        AgendaPlugin plugin = new AgendaPlugin();
        plugin.start(host, family());
        assert host.subscriptions.equals(new LinkedHashSet<>(Arrays.asList("screensaver.state", "screensaver.appearance"))) : host.subscriptions;
        assert host.haSubscriptions.isEmpty() : "no refresh while the screensaver is off";
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family")) && host.status.equals("Reading calendars.");
        Map<String, Object> dentist = event("Dentist", "2099-10-08T15:00:00-06:00", "2099-10-08T16:00:00-06:00");
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert host.calls.isEmpty() && !host.statusError && host.status.startsWith("1 event from 1 calendar") : host.status;

        // The initial screensaver read shows the card with the over-the-screensaver, pass-through spec.
        host.pendingRead.onResult(true, true, null);
        assert host.calls.equals(Arrays.asList("show"));
        // The screensaver starts the 10-minute refresh and reads once right away.
        assert host.haSubscriptions.equals(Collections.singleton(AgendaPlugin.REFRESH)) && host.haCalls.containsKey("calendar.family");
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert host.calls.equals(Arrays.asList("show")) : "the same events do not rebuild the card";
        assert host.spec.onTop() && !host.spec.touchable() && !host.spec.closeOnBack() && host.spec.anchor().equals(OverlaySpec.TOP_LEFT);

        // The 10-minute trigger reads again. The same events do not rebuild the card; a setting change does.
        Map<String, Object> tick = settings("type", "event");
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert host.calls.size() == 1;
        Map<String, Object> topRight = family();
        topRight.put("corner", "Top right");
        plugin.configure(topRight);
        assert host.calls.equals(Arrays.asList("show", "show")) && host.spec.anchor().equals(OverlaySpec.TOP_RIGHT);
        assert host.haCalls.isEmpty() : "a layout change must not read the calendars again";

        // Screensaver off hides it and stops the refresh; a stale read after a newer event is ignored.
        Map<String, Object> idle = settings("active", false);
        plugin.onEvent("ks.screensaver.state", idle);
        assert host.calls.get(host.calls.size() - 1).equals("hide");
        assert host.haSubscriptions.isEmpty() && host.haCalls.isEmpty();
        int before = host.calls.size();
        host.pendingRead.onResult(true, true, null);
        assert host.calls.size() == before && host.haSubscriptions.isEmpty();

        // Preview shows it without the screensaver, and refreshes like it.
        plugin.execute("preview", new HashMap<String, Object>());
        assert host.calls.get(host.calls.size() - 1).equals("show");
        assert host.haSubscriptions.equals(Collections.singleton(AgendaPlugin.REFRESH));

        // Two calendars: the new list is read once the preview's read is back, whose answer is dropped, and the removed calendar's events go.
        PluginHost.CommandCallback stale = host.haCalls.remove("calendar.family");
        List<Object> two = new ArrayList<>();
        two.add(settings("calendar", "calendar.work", "color", "#FF0000"));
        two.add(settings("calendar", "calendar.kids", "color", "#00FF00"));
        plugin.configure(settings("calendars", two));
        assert host.calls.get(host.calls.size() - 1).equals("hide") : "family events must go with the family calendar";
        assert host.haCalls.isEmpty() : "the new read waits for the one still out";
        stale.onResult(true, answer("calendar.family", dentist), null);
        assert host.calls.get(host.calls.size() - 1).equals("hide");
        assert host.haCalls.keySet().equals(new LinkedHashSet<>(Arrays.asList("calendar.work", "calendar.kids"))) : host.haCalls.keySet();
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work", event("Standup", "2099-10-08T09:00:00-06:00", "2099-10-08T09:15:00-06:00")), null);
        host.haCalls.remove("calendar.kids").onResult(false, null, "too_large: Result is larger than 32 KB");
        assert host.calls.get(host.calls.size() - 1).equals("show");
        assert host.statusError && host.status.equals("calendar.kids has more event detail than fits. Lower Days ahead.") : host.status;

        // A later good answer clears the error.
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "resubscribed"));
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work"), null);
        host.haCalls.remove("calendar.kids").onResult(true, answer("calendar.kids", event("Recital", "2099-10-09T18:00:00-06:00", "2099-10-09T19:00:00-06:00")), null);
        assert !host.statusError && host.status.startsWith("1 event from 2 calendars") : host.status;

        // A refused or dropped refresh shows in the status instead of leaving the card silently stale.
        host.subscribed.onResult(false, null, "unauthorized: Unauthorized");
        assert host.statusError && host.status.startsWith("Auto-refresh stopped: unauthorized") : host.status;
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "resubscribed"));
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work"), null);
        host.haCalls.remove("calendar.kids").onResult(true, answer("calendar.kids", event("Recital", "2099-10-09T18:00:00-06:00", "2099-10-09T19:00:00-06:00")), null);
        assert !host.statusError : host.status;
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "ended", "error", settings("code", "invalid_format", "message", "Unknown trigger")));
        assert host.statusError && host.status.startsWith("Auto-refresh stopped: Unknown trigger") : host.status;
        assert host.haCalls.isEmpty() : "an ended subscription must not read again";
        List<Object> renamed = new ArrayList<>();
        renamed.add(settings("calendar", "calendar.work", "color", "#FF0000", "name", "Work"));
        renamed.add(settings("calendar", "calendar.kids", "color", "#0000FF", "icon", "mdi:school"));
        int shows = Collections.frequency(host.calls, "show");
        plugin.configure(settings("calendars", renamed));
        assert host.haCalls.isEmpty() : "a new name, icon or color must not read the calendars again";
        assert Collections.frequency(host.calls, "show") == shows + 1 : "but it redraws the card";
        plugin.configure(settings("calendars", new ArrayList<Object>()));
        assert host.statusError && host.status.equals("Add a calendar in Settings.") : host.status;
        plugin.execute("endPreview", new HashMap<String, Object>());
        assert host.haSubscriptions.isEmpty() : "no refresh once the card is gone";

        boolean rejected = false;
        try { plugin.execute("nope", new HashMap<String, Object>()); } catch (IllegalArgumentException expected) { rejected = true; }
        assert rejected;
        plugin.stop();

        // A fresh install has no calendar and asks for one instead of reading anything.
        Host fresh = new Host();
        new AgendaPlugin().start(fresh, new HashMap<String, Object>());
        assert fresh.haCalls.isEmpty() && fresh.statusError && fresh.status.equals("Add a calendar in Settings.") : fresh.status;

        // Before plugins could call Home Assistant it says which version it needs.
        Host noHa = new Host();
        noHa.noHa = true;
        new AgendaPlugin().start(noHa, family());
        assert noHa.statusError && noHa.status.contains("2026.10.25") : noHa.status;

        // Changing Days ahead with every calendar's read out keeps those answers, then reads each calendar once more.
        Host busy = new Host();
        List<Object> full = new ArrayList<>();
        for (int i = 1; i <= AgendaSettings.MAX_CALENDARS; i++) full.add(settings("calendar", "calendar.c" + i));
        AgendaPlugin waiting = new AgendaPlugin();
        waiting.start(busy, settings("calendars", full));
        waiting.configure(settings("calendars", full, "days", 7));
        assert busy.haCalls.size() == AgendaSettings.MAX_CALENDARS : busy.haCalls.keySet();
        for (int i = 1; i <= AgendaSettings.MAX_CALENDARS; i++) busy.haCalls.remove("calendar.c" + i).onResult(true, answer("calendar.c" + i, dentist), null);
        assert busy.status.startsWith(AgendaSettings.MAX_CALENDARS + " events from " + AgendaSettings.MAX_CALENDARS + " calendars") : busy.status;
        assert busy.haCalls.size() == AgendaSettings.MAX_CALENDARS : "one more read with the new days";

        // Screensaver and preview overlap: the card and its refresh stay until both end, with no second read.
        Host both = new Host();
        AgendaPlugin overlap = new AgendaPlugin();
        overlap.start(both, family());
        both.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        overlap.execute("preview", new HashMap<String, Object>());
        PluginHost.CommandCallback firstSubscribe = both.subscribed;
        both.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        overlap.onEvent("ks.screensaver.state", settings("active", true));
        assert both.haSubscriptions.equals(Collections.singleton(AgendaPlugin.REFRESH)) && both.haCalls.isEmpty();
        assert both.calls.get(both.calls.size() - 1).equals("show") : both.calls;
        overlap.execute("endPreview", new HashMap<String, Object>());
        assert both.haSubscriptions.equals(Collections.singleton(AgendaPlugin.REFRESH)) && both.calls.get(both.calls.size() - 1).equals("show");
        overlap.execute("preview", new HashMap<String, Object>());
        overlap.onEvent("ks.screensaver.state", settings("active", false));
        assert both.haSubscriptions.equals(Collections.singleton(AgendaPlugin.REFRESH)) && both.calls.get(both.calls.size() - 1).equals("show");
        overlap.execute("endPreview", new HashMap<String, Object>());
        assert both.haSubscriptions.isEmpty() && both.calls.get(both.calls.size() - 1).equals("hide");
        // A late reply to that first subscribe does not overwrite the status of the current one.
        overlap.execute("preview", new HashMap<String, Object>());
        firstSubscribe.onResult(false, null, "unauthorized: Unauthorized");
        assert !both.statusError : both.status;

        // A subscribe KS turns away as busy still reads and shows the card, and is tried again once the reads are back.
        Host crowded = new Host();
        AgendaPlugin retry = new AgendaPlugin();
        retry.start(crowded, family());
        crowded.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        crowded.subscribeBusy = true;
        retry.onEvent("ks.screensaver.state", settings("active", true));
        assert crowded.calls.equals(Arrays.asList("show")) && crowded.haSubscriptions.isEmpty() && crowded.haCalls.containsKey("calendar.family");
        crowded.subscribeBusy = false;
        crowded.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert crowded.haSubscriptions.equals(Collections.singleton(AgendaPlugin.REFRESH)) && crowded.haCalls.isEmpty() : "retried without reading again";
        crowded.subscribed.onResult(true, null, null);
        assert !crowded.statusError : crowded.status;

        // With every request turned away no reply comes back to retry from, so the status says the refresh stopped,
        // and the next screensaver start tries again.
        Host jammed = new Host();
        AgendaPlugin stuck = new AgendaPlugin();
        stuck.start(jammed, family());
        jammed.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        jammed.subscribeBusy = true;
        jammed.callBusy = true;
        stuck.onEvent("ks.screensaver.state", settings("active", true));
        assert jammed.calls.equals(Arrays.asList("show")) && jammed.haSubscriptions.isEmpty() && jammed.haCalls.isEmpty();
        assert jammed.statusError && jammed.status.startsWith("Auto-refresh stopped: Kiosk Satellite was busy") : jammed.status;
        jammed.subscribeBusy = false;
        jammed.callBusy = false;
        stuck.onEvent("ks.screensaver.state", settings("active", false));
        stuck.onEvent("ks.screensaver.state", settings("active", true));
        jammed.subscribed.onResult(true, null, null);
        jammed.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert !jammed.statusError && jammed.haSubscriptions.equals(Collections.singleton(AgendaPlugin.REFRESH)) : jammed.status;

        // A read the card asked for while the startup read was out is dropped once the card is hidden again.
        Host blink = new Host();
        AgendaPlugin brief = new AgendaPlugin();
        brief.start(blink, family());
        brief.onEvent("ks.screensaver.state", settings("active", true));
        brief.onEvent("ks.screensaver.state", settings("active", false));
        blink.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert blink.haCalls.isEmpty() && blink.haSubscriptions.isEmpty() : "no read while hidden";

        // An empty agenda shows the chosen message, but only once every calendar has answered without an error.
        Host quiet = new Host();
        AgendaPlugin calm = new AgendaPlugin();
        List<Object> pair = new ArrayList<>();
        pair.add(settings("calendar", "calendar.family"));
        pair.add(settings("calendar", "calendar.work"));
        calm.start(quiet, settings("calendars", pair, "whenEmpty", "No upcoming events"));
        calm.execute("preview", new HashMap<String, Object>());
        assert quiet.calls.isEmpty() : "nothing while the reads are out";
        quiet.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert quiet.calls.isEmpty() : "one calendar is still out";
        quiet.haCalls.remove("calendar.work").onResult(false, null, "unknown_error: Calendar unavailable");
        assert quiet.calls.isEmpty() : "a failed read is not an empty calendar";
        quiet.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        quiet.haCalls.remove("calendar.work").onResult(true, answer("calendar.work"), null);
        assert quiet.calls.equals(Arrays.asList("show")) && "No upcoming events".equals(((AgendaCard) quiet.factory).emptyMessage) : quiet.calls;
        calm.configure(settings("calendars", pair));
        assert quiet.calls.get(quiet.calls.size() - 1).equals("hide") : "Hide the card takes it away again";
        // The card keeps the message for when today's events end, and drops it once a calendar's latest read fails.
        calm.configure(settings("calendars", pair, "whenEmpty", "No upcoming events"));
        Map<String, Object> recital = event("Recital", "2099-10-09T18:00:00-06:00", "2099-10-09T19:00:00-06:00");
        calm.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        quiet.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", recital), null);
        quiet.haCalls.remove("calendar.work").onResult(true, answer("calendar.work"), null);
        assert "No upcoming events".equals(((AgendaCard) quiet.factory).emptyMessage);
        calm.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        quiet.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", recital), null);
        quiet.haCalls.remove("calendar.work").onResult(false, null, "unknown_error: Calendar unavailable");
        assert ((AgendaCard) quiet.factory).emptyMessage == null : "stale answers must not promise an empty calendar";

        // Reads out: a routine refresh keeps the message up, a wider Days ahead hides it until the new window is read,
        // and a refresh KS turns away whole takes it down.
        Host waits = new Host();
        AgendaPlugin patient = new AgendaPlugin();
        List<Object> one = Collections.<Object>singletonList(settings("calendar", "calendar.family"));
        patient.start(waits, settings("calendars", one, "whenEmpty", "Nothing planned", "days", 1));
        patient.execute("preview", new HashMap<String, Object>());
        waits.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert waits.haCalls.containsKey("calendar.family") : "the preview's read follows the startup read";
        assert waits.calls.equals(Arrays.asList("show")) && "Nothing planned".equals(((AgendaCard) waits.factory).emptyMessage)
            : "a full read of this window may say it is empty while a refresh is out";
        waits.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        patient.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        assert waits.calls.equals(Arrays.asList("show")) : "a routine refresh keeps the message up";
        waits.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        patient.configure(settings("calendars", one, "whenEmpty", "Nothing planned", "days", 3));
        assert waits.calls.get(waits.calls.size() - 1).equals("hide") : "a one-day answer cannot say three days are empty";
        waits.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert waits.calls.get(waits.calls.size() - 1).equals("show") && "Nothing planned".equals(((AgendaCard) waits.factory).emptyMessage);
        patient.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        patient.configure(settings("calendars", one, "whenEmpty", "Nothing planned", "days", 7));
        assert waits.calls.get(waits.calls.size() - 1).equals("hide") : "a wider window queued behind a refresh hides it too";
        waits.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert waits.calls.get(waits.calls.size() - 1).equals("hide") && waits.haCalls.containsKey("calendar.family") : "until the week is read";
        waits.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert waits.calls.get(waits.calls.size() - 1).equals("show") && "Nothing planned".equals(((AgendaCard) waits.factory).emptyMessage);
        waits.callBusy = true;
        patient.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        assert waits.calls.get(waits.calls.size() - 1).equals("hide") && waits.haCalls.isEmpty() : "a refresh turned away whole takes the message down";

        // Answers cover the window they were read for. Midnight moves the window, so yesterday's empty answer cannot
        // say today is empty: the message waits for today's read.
        Agenda.Window oct23 = new Agenda.Window(Instant.parse("2026-10-23T06:00:00Z"), Instant.parse("2026-10-24T06:00:00Z"));
        assert oct23.covers(ZonedDateTime.of(2026, 10, 23, 23, 50, 0, 0, ZONE), 1);
        assert !oct23.covers(ZonedDateTime.of(2026, 10, 24, 0, 10, 0, 0, ZONE), 1) : "midnight moved the window";
        assert !oct23.covers(ZonedDateTime.of(2026, 10, 23, 12, 0, 0, 0, ZONE), 2) : "a wider window";
        assert !oct23.covers(ZonedDateTime.of(2026, 10, 22, 12, 0, 0, 0, ZONE), 1) : "a clock set back";
        assert !oct23.covers(ZonedDateTime.of(2026, 10, 23, 12, 0, 0, 0, ZoneId.of("Asia/Tokyo")), 1) : "the same date in another zone";
        // Across the end of daylight saving the day is 25 hours long, and a read of it still covers it.
        ZonedDateTime fallBack = ZonedDateTime.of(2026, 11, 1, 0, 0, 0, 0, ZONE);
        assert new Agenda.Window(fallBack.toInstant(), fallBack.plusDays(1).toInstant()).covers(fallBack.plusHours(23), 1);
        // Where daylight saving skips midnight the day starts at 01:00, yet still ends at the next midnight.
        ZoneId santiago = ZoneId.of("America/Santiago");
        assert LocalDate.of(2026, 9, 6).atStartOfDay(santiago).getHour() == 1 : "September 6 starts at 01:00 in Santiago";
        Agenda.Window twoDays = new Agenda.Window(LocalDate.of(2026, 9, 5).atStartOfDay(santiago).toInstant(),
            LocalDate.of(2026, 9, 7).atStartOfDay(santiago).toInstant());
        assert twoDays.covers(ZonedDateTime.of(2026, 9, 6, 12, 0, 0, 0, santiago), 1) : "a read of September 5 and 6 covers September 6";
        Host night = new Host();
        AgendaPlugin late = new AgendaPlugin();
        late.clock = Clock.fixed(Instant.parse("2026-10-24T05:50:00Z"), ZONE); // 23:50 on October 23
        late.start(night, settings("calendars", one, "whenEmpty", "All done for today", "days", 1));
        late.execute("preview", new HashMap<String, Object>());
        night.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        night.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        AgendaCard evening = (AgendaCard) night.factory;
        assert "All done for today".equals(evening.emptyMessage) && evening.covered.until.equals(Instant.parse("2026-10-24T06:00:00Z"));
        late.clock = Clock.fixed(Instant.parse("2026-10-24T06:10:00Z"), ZONE); // 00:10 on October 24
        late.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        assert night.calls.get(night.calls.size() - 1).equals("hide") : "yesterday's answer cannot say today is empty";
        night.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        AgendaCard morning = (AgendaCard) night.factory;
        assert night.calls.get(night.calls.size() - 1).equals("show") && "All done for today".equals(morning.emptyMessage)
            && morning.covered.until.equals(Instant.parse("2026-10-25T06:00:00Z"));
        // A clock set back to a day never read, and a move to another zone, wait for a read of the window shown.
        late.clock = Clock.fixed(Instant.parse("2026-10-23T18:00:00Z"), ZONE);
        late.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        assert night.calls.get(night.calls.size() - 1).equals("hide") : "October 24's answer says nothing about October 23";
        night.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert night.calls.get(night.calls.size() - 1).equals("show");
        late.clock = Clock.fixed(Instant.parse("2026-10-23T18:00:00Z"), ZoneId.of("Asia/Tokyo"));
        late.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
        assert night.calls.get(night.calls.size() - 1).equals("hide") : "Denver's October 23 is not Tokyo's October 24";
        night.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert night.calls.get(night.calls.size() - 1).equals("show") && ((AgendaCard) night.factory).covered.from.equals(Instant.parse("2026-10-23T15:00:00Z"));

        // Where daylight saving skips midnight, a read still ends at the next midnight, so no event past the window can push
        // the answer over KS's 32 KB limit.
        Host chile = new Host();
        AgendaPlugin southern = new AgendaPlugin();
        southern.clock = Clock.fixed(ZonedDateTime.of(2026, 9, 6, 12, 0, 0, 0, santiago).toInstant(), santiago);
        southern.start(chile, settings("calendars", one, "days", 1));
        assert chile.lastEnd.startsWith("2026-09-07T00:00:00") : chile.lastEnd;

        // With the device's own clock, a time zone change takes effect at once rather than keeping the zone it started in.
        TimeZone homeZone = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
            Host moving = new Host();
            AgendaPlugin traveller = new AgendaPlugin();
            traveller.start(moving, settings("calendars", one, "whenEmpty", "Nothing planned"));
            traveller.execute("preview", new HashMap<String, Object>());
            moving.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
            moving.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
            assert moving.calls.get(moving.calls.size() - 1).equals("show");
            TimeZone.setDefault(TimeZone.getTimeZone("America/Denver"));
            traveller.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, tick);
            assert moving.calls.get(moving.calls.size() - 1).equals("hide") : "Tokyo's day is not Denver's";
        } finally {
            TimeZone.setDefault(homeZone);
        }

        // Settings that change before their answer lands: the card carries the newest coverage, not the one it was built with.
        Host flip = new Host();
        AgendaPlugin fickle = new AgendaPlugin();
        fickle.clock = Clock.fixed(Instant.parse("2026-10-24T05:50:00Z"), ZONE);
        fickle.start(flip, settings("calendars", one, "whenEmpty", "All done for today", "days", 1));
        fickle.execute("preview", new HashMap<String, Object>());
        flip.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        flip.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        fickle.configure(settings("calendars", one, "whenEmpty", "All done for today", "days", 7));
        fickle.configure(settings("calendars", one, "whenEmpty", "All done for today", "days", 1));
        fickle.clock = Clock.fixed(Instant.parse("2026-10-24T06:10:00Z"), ZONE);
        flip.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert ((AgendaCard) flip.factory).covered.covers(ZonedDateTime.now(fickle.clock), 1) : "the week's answer covers today";

        // A calendar removed and added back must be read again before the card may say the agenda is empty.
        Host again = new Host();
        AgendaPlugin returning = new AgendaPlugin();
        returning.start(again, settings("calendars", pair, "whenEmpty", "Nothing planned"));
        returning.execute("preview", new HashMap<String, Object>());
        for (int round = 0; round < 2; round++) {
            again.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
            again.haCalls.remove("calendar.work").onResult(true, answer("calendar.work"), null);
        }
        assert again.calls.get(again.calls.size() - 1).equals("show");
        returning.configure(settings("calendars", one, "whenEmpty", "Nothing planned"));
        again.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        returning.configure(settings("calendars", pair, "whenEmpty", "Nothing planned"));
        assert again.calls.get(again.calls.size() - 1).equals("hide") && again.haCalls.containsKey("calendar.work") : "work's old answer is gone";

        // The Calendar picker lists only calendar entities, read from Home Assistant while the settings page is open.
        Host page = new Host();
        AgendaPlugin picker = new AgendaPlugin();
        picker.start(page, family());
        picker.onEvent("settings.page", settings("open", true));
        assert page.listing() : page.haSubscriptions;
        page.listed.onResult(true, null, null);
        String longName = new String(new char[100]).replace('\0', 'x');
        List<Object> listRows = new ArrayList<>();
        listRows.add(Arrays.asList("calendar.work", "Work"));
        listRows.add(Arrays.asList("light.kitchen", "Kitchen"));
        listRows.add(Arrays.asList("calendar.unnamed", " "));
        listRows.add("not a row");
        listRows.add(Arrays.asList("calendar.long", longName));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("result", Arrays.asList(listRows, 3))));
        assert AgendaPlugin.CALENDAR_CHOICES.equals(page.choicesKey);
        assert Arrays.equals(page.choiceIds, new String[] {"calendar.work", "calendar.unnamed", "calendar.long"}) : Arrays.toString(page.choiceIds);
        assert page.choiceLabels[0].equals("Work") && page.choiceLabels[1].equals("calendar.unnamed") && page.choiceLabels[2].length() == 80;
        assert !page.listing() : "one answer is enough";
        assert page.results.isEmpty() : "an open page needs no run report";
        picker.onEvent("settings.page", settings("open", false));
        assert !page.listing() : "closing the page reads nothing";
        // Refresh reports on its run: a template error, then a list.
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r1"));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("error", "UndefinedError: boom", "level", "ERROR")));
        assert page.results.get(page.results.size() - 1).startsWith("r1 error: Home Assistant could not list the calendars") : page.results;
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r2"));
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r3"));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("result", Arrays.asList(listRows, 3))));
        assert page.results.get(page.results.size() - 1).equals("r3 success: Found 3 calendars.") : "a second Refresh waits on the same answer";
        picker.onEvent("settings.choices", settings("key", "something.else", "run", "r4"));
        assert !page.listing() : "only the Calendar field's Refresh lists calendars";
        page.subscribeBusy = true;
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r5"));
        assert page.results.get(page.results.size() - 1).startsWith("r5 error: Kiosk Satellite is busy") : page.results;
        page.subscribeBusy = false;
        assert AgendaPlugin.parseCalendars("[['calendar.a', 'A']]") == null : "an unparsed string is not a list";
        // The template's byte budget counts each name character at the most KS's measure can give it, so a list that
        // passes the budget can never come back too_large. A vertical tab (U+000B) takes six bytes.
        for (int codePoint = 0; codePoint <= 0x10FFFF; codePoint++) {
            if (codePoint >= 0xD800 && codePoint <= 0xDFFF) continue;
            assert dartJsonBytes(codePoint) <= AgendaPlugin.NAME_CHAR_BYTES : "U+" + Integer.toHexString(codePoint);
        }
        assert AgendaPlugin.LIST_TEMPLATE.contains("(name | length) * " + AgendaPlugin.NAME_CHAR_BYTES + " + 8") && AgendaPlugin.LIST_TEMPLATE.contains("ns.size + cost <= 25000");
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r5b"));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("result", listRows)));
        assert page.results.get(page.results.size() - 1).startsWith("r5b error: Home Assistant sent the calendars in a form") : "rows without their total";
        // KS's choice limits hold whatever Home Assistant sends, so publishing never throws into onEvent.
        List<Object> plenty = new ArrayList<>();
        for (int i = 0; i < 205; i++) plenty.add(Arrays.asList("calendar.c" + i, "Calendar " + i));
        plenty.add(0, Arrays.asList("calendar." + new String(new char[600]).replace('\0', 'x'), "Too long an ID"));
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r6"));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("result", Arrays.asList(plenty, plenty.size()))));
        assert page.choiceIds.length == 200 && page.choiceIds[0].equals("calendar.c0") : page.choiceIds.length;
        assert page.results.get(page.results.size() - 1).equals("r6 success: Listed 200 of 206 calendars. The rest do not fit in Kiosk Satellite's limits.") : page.results;
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r7"));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("result", Arrays.asList(new ArrayList<Object>(), 0))));
        assert page.choiceIds.length == 0 && page.results.get(page.results.size() - 1).equals("r7 success: Home Assistant has no calendars.");
        // A list too big for KS's events ends with an error, and the next Refresh reads again.
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r8"));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "too_large"));
        assert page.results.get(page.results.size() - 1).startsWith("r8 error: The calendar list is too large") && !page.listing();
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r9"));
        assert page.listing() : "Refresh is not stuck behind the failed listing";
        // The page opening again while that Refresh waits keeps its run, so the run still gets its answer.
        picker.onEvent("settings.page", settings("open", true));
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("result", Arrays.asList(listRows, 3))));
        assert page.results.get(page.results.size() - 1).equals("r9 success: Found 3 calendars.") : page.results;
        // A canceled Refresh stops the listing instead of leaving it to reconnect for nothing.
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r10"));
        int reports = page.results.size();
        picker.onEvent("settings.cancel", settings("run", "r10", "reason", "canceled"));
        assert !page.listing() && page.results.size() == reports : "nothing to report on a canceled run";
        picker.onEvent("settings.cancel", settings("run", "someone-else", "reason", "canceled"));
        // KS answers a canceled subscribe late. That reply belongs to the canceled attempt, not to the one replacing it.
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r11"));
        PluginHost.CommandCallback canceledReply = page.listed;
        String canceledKey = page.listKey;
        picker.onEvent("settings.cancel", settings("run", "r11", "reason", "replaced"));
        picker.onEvent("settings.choices", settings("key", AgendaPlugin.CALENDAR_CHOICES, "run", "r12"));
        assert !page.listKey.equals(canceledKey) : "each attempt has its own key";
        canceledReply.onResult(false, null, "unsubscribed: Subscription canceled");
        picker.onEvent("ks.ha.subscription." + canceledKey, settings("type", "too_large"));
        assert page.listing() && !page.results.get(page.results.size() - 1).startsWith("r12") : "the replacement is untouched";
        picker.onEvent("ks.ha.subscription." + page.listKey, settings("type", "event", "event", settings("result", Arrays.asList(listRows, 3))));
        assert page.results.get(page.results.size() - 1).equals("r12 success: Found 3 calendars.") : page.results;

        // A tap on the card opens the app, a failure says what it needs, and over KS's limits a tap does nothing rather
        // than throw on the main thread.
        Host tapper = new Host();
        AgendaPlugin tapping = new AgendaPlugin();
        Map<String, Object> openApp = family();
        openApp.put("tap", "Open an app");
        openApp.put("app", "com.example.calendar");
        tapping.start(tapper, openApp);
        tapper.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        tapping.execute("preview", new HashMap<String, Object>());
        AgendaCard tappable = (AgendaCard) tapper.factory;
        assert tapper.spec.touchable() && tappable.onTap != null;
        tappable.onTap.run();
        assert tapper.commands.contains("launchApp {package=com.example.calendar}") : tapper.commands;
        tapper.commandCallbacks.get("launchApp").onResult(false, null, "Unknown command launchApp");
        assert tapper.statusError && tapper.status.contains("2026.10.39") : tapper.status;
        tapper.commandsBusy = true;
        tappable.onTap.run();
        tapper.commandsBusy = false;
        // The App picker lists the launcher apps while the settings page is open, and Refresh reports on its run.
        tapper.commands.clear();
        tapping.onEvent("settings.page", settings("open", true));
        assert tapper.commands.contains("getLauncherApps {}") : tapper.commands;
        List<Object> launcher = new ArrayList<>();
        launcher.add(settings("package", "com.example.calendar", "label", "Calendar"));
        launcher.add(settings("package", "", "label", "No package"));
        launcher.add(settings("package", "com.example.calendar", "label", "Twice"));
        launcher.add(settings("package", "org.example.notes", "label", " "));
        tapper.commandCallbacks.get("getLauncherApps").onResult(true, launcher, null);
        assert AgendaPlugin.APP_CHOICES.equals(tapper.choicesKey) && Arrays.equals(tapper.choiceIds, new String[] {"com.example.calendar", "org.example.notes"}) : Arrays.toString(tapper.choiceIds);
        assert tapper.choiceLabels[0].equals("Calendar") && tapper.choiceLabels[1].equals("org.example.notes");
        tapping.onEvent("settings.choices", settings("key", AgendaPlugin.APP_CHOICES, "run", "a1"));
        tapper.commandCallbacks.get("getLauncherApps").onResult(false, null, "Unknown command getLauncherApps");
        assert tapper.results.get(tapper.results.size() - 1).startsWith("a1 error: Kiosk Satellite could not list its apps") && tapper.results.get(tapper.results.size() - 1).contains("2026.10.39");
        tapper.commandsBusy = true;
        tapping.onEvent("settings.choices", settings("key", AgendaPlugin.APP_CHOICES, "run", "a2"));
        assert tapper.results.get(tapper.results.size() - 1).startsWith("a2 error: Kiosk Satellite is busy");
        tapper.commandsBusy = false;
        // A canceled App Refresh publishes nothing when its answer comes late, and the page opening while a Refresh waits
        // keeps that run, so it still gets its answer.
        String[] listedApps = tapper.choiceIds;
        tapping.onEvent("settings.choices", settings("key", AgendaPlugin.APP_CHOICES, "run", "a3"));
        PluginHost.CommandCallback canceledApps = tapper.commandCallbacks.get("getLauncherApps");
        int appReports = tapper.results.size();
        tapping.onEvent("settings.cancel", settings("run", "a3", "reason", "canceled"));
        canceledApps.onResult(true, Collections.singletonList(settings("package", "canceled.app", "label", "Canceled")), null);
        assert tapper.choiceIds == listedApps && tapper.results.size() == appReports : "a canceled Refresh changes nothing";
        tapping.onEvent("settings.choices", settings("key", AgendaPlugin.APP_CHOICES, "run", "a4"));
        tapper.commands.clear();
        tapping.onEvent("settings.page", settings("open", true));
        assert !tapper.commands.contains("getLauncherApps {}") : "the page joins the listing on its way";
        tapper.commandCallbacks.get("getLauncherApps").onResult(true, launcher, null);
        assert tapper.results.get(tapper.results.size() - 1).equals("a4 success: Found 2 apps.") : tapper.results;
        // KS's choice limits hold for apps too: 200 at most, IDs of 512 characters at most.
        List<Object> manyApps = new ArrayList<>();
        manyApps.add(settings("package", "app." + new String(new char[600]).replace('\0', 'x'), "label", "Too long"));
        for (int i = 0; i < 205; i++) manyApps.add(settings("package", "app.a" + i, "label", "App " + i));
        List<String[]> parsedApps = AgendaPlugin.parseApps(manyApps);
        assert parsedApps.size() == 200 && parsedApps.get(0)[0].equals("app.a0") : parsedApps.size();

        // Wake the screen leaves the card visual only, with nothing to run on a tap.
        tapping.configure(family());
        assert !tapper.spec.touchable() && ((AgendaCard) tapper.factory).onTap == null;

        // An older KS without overlays reports it instead of failing.
        Host old = new Host();
        old.older = true;
        AgendaPlugin legacy = new AgendaPlugin();
        legacy.start(old, family());
        old.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        legacy.execute("preview", new HashMap<String, Object>());
        assert old.statusError && old.status.contains("native overlays") : old.status;

        // Up to 2026.10.12 the classes are missing outright, which must not escape the callback.
        Host missing = new Host();
        missing.missingClass = true;
        AgendaPlugin early = new AgendaPlugin();
        early.start(missing, family());
        missing.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        early.execute("preview", new HashMap<String, Object>());
        assert missing.statusError && missing.status.contains("after 2026.10.12") : missing.status;

        // Night colors: the read takes the Flip card color, else the night background, else black; a large color as a
        // Double keeps its bits; day reads null.
        assert AgendaPlugin.night(settings("night", false, "textColor", 4294901760.0)) == null && AgendaPlugin.night(settings("night", true)) == null;
        int[] red = AgendaPlugin.night(settings("night", true, "textColor", 4294901760.0, "backgroundColor", 4278190080L, "cardColor", null));
        assert red[0] == 0xFFFF0000 && red[1] == 0xFF000000;
        assert AgendaPlugin.night(settings("night", true, "textColor", 0xFFFF0000, "backgroundColor", 0xFF000000, "cardColor", 0xFF220000))[1] == 0xFF220000;
        assert AgendaPlugin.night(settings("night", true, "textColor", 0xFFFF0000))[1] == 0xFF000000 : "black when no color is sent";
        assert AgendaPlugin.night(settings("night", true, "textColor", 4294901760L))[0] == 0xFFFF0000 : "a Long, as KS sends one above 2^31";
        // The card redraws once when night starts or ends, and not again for the same colors.
        Host dusk = new Host();
        AgendaPlugin evening2 = new AgendaPlugin();
        evening2.start(dusk, family());
        assert dusk.appearanceRead != null;
        dusk.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        evening2.execute("preview", new HashMap<String, Object>());
        assert ((AgendaCard) dusk.factory).night == null;
        int drawn = dusk.calls.size();
        Map<String, Object> dark = settings("view", "clock", "night", true, "textColor", 4294901760.0, "backgroundColor", 4278190080.0,
            "cardColor", null, "widgetsHidden", false);
        dusk.appearanceRead.onResult(true, dark, null);
        assert dusk.calls.size() == drawn + 1 && Arrays.equals(((AgendaCard) dusk.factory).night, new int[] {0xFFFF0000, 0xFF000000});
        evening2.onEvent("ks.screensaver.appearance", dark);
        assert dusk.calls.size() == drawn + 1 : "the same night colors draw nothing new";
        evening2.onEvent("ks.screensaver.appearance", settings("view", "clock", "night", false, "textColor", 0xFFFFFFFF, "backgroundColor", null));
        assert dusk.calls.size() == drawn + 2 && ((AgendaCard) dusk.factory).night == null : "day brings white back";
        // A Clock cleared of its widgets at night hides the card and its refresh trigger; Show preview still shows it,
        // and the day reads the calendars again.
        Host clearHost = new Host();
        AgendaPlugin clearing = new AgendaPlugin();
        clearing.start(clearHost, family());
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        clearHost.pendingRead.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") && !clearHost.haSubscriptions.isEmpty();
        Map<String, Object> cleared = new HashMap<>(dark);
        cleared.put("widgetsHidden", true);
        clearing.onEvent("ks.screensaver.appearance", cleared);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haSubscriptions.isEmpty() : clearHost.calls;
        clearing.execute("preview", new HashMap<String, Object>());
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") && ((AgendaCard) clearHost.factory).night != null;
        clearing.execute("endPreview", new HashMap<String, Object>());
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide");
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null); // the preview's read
        clearing.onEvent("ks.screensaver.appearance", settings("view", "clock", "night", false, "textColor", 0xFFFFFFFF, "widgetsHidden", false));
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haCalls.isEmpty() : "hidden until KS says it still runs";
        clearHost.pendingRead.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") && clearHost.haCalls.containsKey("calendar.family") : "the day reads again";
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        // Dismissing a cleared Clock: KS clears the view before it says the screensaver ended. The card stays hidden, with
        // no refresh trigger and no read, while KS answers whether it still runs.
        Map<String, Object> gone = settings("view", null, "night", false, "textColor", null, "backgroundColor", null, "cardColor", null,
            "widgetsHidden", false);
        clearing.onEvent("ks.screensaver.appearance", cleared);
        int hiddenCalls = clearHost.calls.size();
        clearing.onEvent("ks.screensaver.appearance", gone);
        assert clearHost.calls.size() == hiddenCalls && clearHost.haSubscriptions.isEmpty() && clearHost.haCalls.isEmpty() : clearHost.calls;
        clearHost.pendingRead.onResult(true, false, null);
        clearing.onEvent("ks.screensaver.state", settings("active", false));
        assert clearHost.calls.size() == hiddenCalls && clearHost.haSubscriptions.isEmpty() && clearHost.haCalls.isEmpty();
        // A Dim screensaver has no view either: when KS says it still runs, the card comes back.
        clearing.onEvent("ks.screensaver.state", settings("active", true));
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearing.onEvent("ks.screensaver.appearance", gone);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide");
        clearHost.pendingRead.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") && !clearHost.haSubscriptions.isEmpty();
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        // The state event is newer than the read: it ends the wait, and the late answer changes nothing.
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearing.onEvent("ks.screensaver.appearance", gone);
        PluginHost.CommandCallback lateAnswer = clearHost.pendingRead;
        clearing.onEvent("ks.screensaver.state", settings("active", false));
        hiddenCalls = clearHost.calls.size();
        lateAnswer.onResult(true, true, null);
        assert clearHost.calls.size() == hiddenCalls && clearHost.haSubscriptions.isEmpty() && clearHost.haCalls.isEmpty();
        // Two waits in a row: the first answer is older than the state events between them, so only the second counts.
        clearing.onEvent("ks.screensaver.state", settings("active", true));
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearing.onEvent("ks.screensaver.appearance", gone);
        PluginHost.CommandCallback firstAnswer = clearHost.pendingRead;
        clearing.onEvent("ks.screensaver.state", settings("active", false));
        clearing.onEvent("ks.screensaver.state", settings("active", true));
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearing.onEvent("ks.screensaver.appearance", gone);
        firstAnswer.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haCalls.isEmpty() : "the older answer is ignored";
        clearHost.pendingRead.onResult(true, false, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide");
        // With the read turned away (the plugin's own requests fill KS's budget) the card stays hidden and asks again a
        // second later until KS takes it.
        List<Runnable> retries = new ArrayList<>();
        clearing.later = (task, millis) -> {
            assert millis == 1_000;
            retries.add(task);
        };
        clearing.onEvent("ks.screensaver.state", settings("active", true));
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearHost.saverBusy = true;
        clearing.onEvent("ks.screensaver.appearance", gone);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haSubscriptions.isEmpty() && retries.size() == 1;
        retries.remove(0).run();
        assert retries.size() == 1 && clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") : "refused again, asks again";
        clearHost.saverBusy = false;
        retries.remove(0).run();
        assert retries.isEmpty() && clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haCalls.isEmpty();
        clearHost.pendingRead.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") : "the retried answer decides";
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        // Home Assistant calls hold the budget for up to 30 seconds: a slot freeing after 30 refusals still gets through,
        // with no screensaver event to help.
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearHost.saverBusy = true;
        clearing.onEvent("ks.screensaver.appearance", gone);
        for (int i = 0; i < 30; i++) retries.remove(0).run();
        clearHost.saverBusy = false;
        retries.remove(0).run();
        assert retries.isEmpty() && clearHost.calls.get(clearHost.calls.size() - 1).equals("hide");
        clearHost.pendingRead.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") : "recovers on its own";
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        // After 40 retries it stops and waits for KS's next screensaver event.
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearHost.saverBusy = true;
        clearing.onEvent("ks.screensaver.appearance", gone);
        for (int i = 0; i < 40; i++) retries.remove(0).run();
        assert retries.isEmpty() && clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") : "bounded";
        clearHost.saverBusy = false;
        clearing.onEvent("ks.screensaver.state", settings("active", true));
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show");
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        // A retry that a newer state event overtook may still ask, but its answer is ignored.
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearHost.saverBusy = true;
        clearing.onEvent("ks.screensaver.appearance", gone);
        clearHost.saverBusy = false;
        clearing.onEvent("ks.screensaver.state", settings("active", true));
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show");
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        retries.remove(0).run();
        clearHost.pendingRead.onResult(true, false, null);
        assert retries.isEmpty() && clearHost.calls.get(clearHost.calls.size() - 1).equals("show") : "the late answer is ignored";

        // The blanked screen (Night mode's black screen-off, the screen-off timer) hides the card too; leaving it for the
        // Clock shows it, and its dismissal waits like a cleared Clock's.
        Map<String, Object> blank = settings("view", "blank", "night", false, "textColor", null, "backgroundColor", null, "cardColor", null,
            "widgetsHidden", false);
        clearing.onEvent("ks.screensaver.appearance", blank);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haSubscriptions.isEmpty() : "no card on a blanked screen";
        clearing.onEvent("ks.screensaver.appearance", dark);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haSubscriptions.isEmpty();
        clearHost.pendingRead.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") && !clearHost.haSubscriptions.isEmpty();
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        clearing.onEvent("ks.screensaver.appearance", blank);
        hiddenCalls = clearHost.calls.size();
        clearing.onEvent("ks.screensaver.appearance", gone);
        clearHost.pendingRead.onResult(true, false, null);
        clearing.onEvent("ks.screensaver.state", settings("active", false));
        assert clearHost.calls.size() == hiddenCalls && clearHost.haSubscriptions.isEmpty() && clearHost.haCalls.isEmpty()
            : "dismissing a blanked screen shows nothing";

        // Two waits with no state event between them: the first answer is older than the appearance events after it.
        clearing.onEvent("ks.screensaver.state", settings("active", true));
        clearHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearing.onEvent("ks.screensaver.appearance", gone);
        PluginHost.CommandCallback olderAnswer = clearHost.pendingRead;
        clearing.onEvent("ks.screensaver.appearance", cleared);
        clearing.onEvent("ks.screensaver.appearance", gone);
        olderAnswer.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("hide") && clearHost.haCalls.isEmpty() : "the older answer is ignored";
        clearHost.pendingRead.onResult(true, true, null);
        assert clearHost.calls.get(clearHost.calls.size() - 1).equals("show") : "the newer answer decides";

        // A late read loses to an event that came after it was sent; a failed read changes nothing.
        Host lateHost = new Host();
        AgendaPlugin lateRead = new AgendaPlugin();
        lateRead.start(lateHost, family());
        lateHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        lateRead.execute("preview", new HashMap<String, Object>());
        lateRead.onEvent("ks.screensaver.appearance", dark);
        lateHost.appearanceRead.onResult(true, settings("night", false, "textColor", 0xFFFFFFFF), null);
        assert ((AgendaCard) lateHost.factory).night != null : "the later event wins";
        Host failedHost = new Host();
        AgendaPlugin failedRead = new AgendaPlugin();
        failedRead.start(failedHost, family());
        failedHost.appearanceRead.onResult(false, null, "unknown_command");
        failedHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        failedRead.execute("preview", new HashMap<String, Object>());
        assert ((AgendaCard) failedHost.factory).night == null;
        // KS 2026.10.39 and older refuse the event: the plugin starts anyway with white text.
        Host noNight = new Host();
        noNight.noAppearance = true;
        AgendaPlugin daytime = new AgendaPlugin();
        daytime.start(noNight, family());
        noNight.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        daytime.execute("preview", new HashMap<String, Object>());
        assert noNight.appearanceRead == null && ((AgendaCard) noNight.factory).night == null;

        nowPlayingVisibility();
        viewGoneAndAlarm();
        System.out.println("AgendaTest passed");
    }

    static Map<String, Object> filteredCalendar(String id, Object... rules) {
        return settings("calendar", id, "filters", Arrays.asList(rules));
    }

    static AgendaSettings.Style filteredStyle(Object... rules) {
        return AgendaSettings.parse(settings("calendars", Collections.singletonList(filteredCalendar("calendar.family", rules))))
            .calendars.get("calendar.family");
    }

    @SuppressWarnings("unchecked")
    static List<AgendaEvent> cardEvents(Host host) {
        try {
            java.lang.reflect.Field field = AgendaCard.class.getDeclaredField("events");
            field.setAccessible(true);
            return (List<AgendaEvent>) field.get(host.factory);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    static void eventFilters() {
        // Each row has a positive match and a near miss; punctuation is always literal.
        String[][] cases = {
            {"Prefix", "Private:", "PRIVATE: appointment", "Not Private: appointment"},
            {"Prefix", "private-", "private-appointment", "my-private-appointment"},
            {"Prefix", "personal:", "Personal: appointment", "appointment personal:"},
            {"Suffix", "-personal", "Appointment-PERSONAL", "Appointment-personalization"},
            {"Contains", "[private]", "Appointment [PRIVATE] today", "Appointment [private-ish] today"},
            {"Contains", "{kids}", "Trip {kids}", "Trip kids"},
            {"Contains", ".*", "Literal .* marker", "Any other title"},
            {"Prefix", "[", "[unclosed", "unclosed"},
            {"Suffix", "\\", "Ends in \\", "Ends in slash /"},
            {"Contains", "a,b|c", "a,b|c together", "only b"},
            {"Contains", "\\E.*", "Literal \\E.* marker", "Any other title"},
            {"Prefix", "🔒", "🔒 Appointment", "Public 🔒"},
            {"Suffix", "🔒", "Appointment 🔒\uFE0F", "🔒 Appointment"},
            {"Contains", "👦", "Trip 👦 today", "Trip 👧 today"},
            {"Contains", "[👨‍👩‍👦]", "Holiday [👨‍👩‍👦]", "Holiday [👨‍👩‍👧]"},
            {"Prefix", "👦🏽", "👦🏽 Club", "👦🏻 Club"},
            {"Contains", "❤️", "A ❤ event", "A 💙 event"},
            {"Contains", "♥\uFE0E", "A ♥\uFE0F event", "A ♠ event"},
            {"Prefix", "Privé:", "PRIVE\u0301: rendezvous", "Prive: rendezvous"},
            {"Contains", "[私用]", "予定[私用]です", "予定[仕事]です"},
            {"Contains", "[私用]\u3000", "予定[私用]です", "予定[仕事]です"},
            {"Prefix", "Private:\u00A0", "Private: Dentist", "Not private: Dentist"},
            {"Prefix", "ЛИЧНОЕ:", "личное: встреча", "встреча личное:"},
            {"Prefix", "ΟΣ", "οσ appointment", "other appointment"},
            {"Contains", "Straße", "STRAẞE event", "Strand event"},
            {"Prefix", "izin:", "İzin: doktor", "Doktor izin:"},
            {"Prefix", "İzin:", "İZİN: doktor", "Doktor İZİN:"},
            {"Contains", "kişisel", "Doktor KİŞİSEL", "Doktor"}
        };
        for (String[] row : cases) {
            AgendaSettings.Style style = filteredStyle(settings("mode", row[0], "text", row[1]));
            assert style.hides(row[2]) : Arrays.toString(row);
            assert !style.hides(row[3]) : Arrays.toString(row);
        }
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            assert filteredStyle(settings("text", "PRIVATE:")).hides("private: appointment") : "matching must not depend on the device locale";
        } finally { Locale.setDefault(before); }
        assert !filteredStyle().hides("Private: visible by default");
        assert !AgendaSettings.parse(family()).calendars.get("calendar.family").hides("Private: legacy settings");
        assert !filteredStyle(null, 1, settings("text", ""), settings("text", " \t\n\u00A0\u3000 "), settings("text", "\uFE0F"),
            settings("text", 42), settings("mode", "Regex", "text", "private")).hides("private") : "blank or invalid rules must not hide everything";
        assert filteredStyle(settings("text", "private  -")).hides(AgendaEvent.parse(
            event("private  - appointment", "2026-10-08", "2026-10-09"), ZONE, "calendar.family").summary)
            : "filters must follow the title's whitespace cleanup";
        AgendaSettings.Style multiple = filteredStyle(settings("text", "Private:"), settings("mode", "Suffix", "text", "-personal"),
            settings("mode", "Contains", "text", "[kids]"));
        assert multiple.hides("Private: dentist") && multiple.hides("Dentist-personal") && multiple.hides("Dentist [kids] tomorrow");
        assert !multiple.hides("Dentist");
        assert filteredStyle(settings("mode", "Contains", "text", "👦")).hides("Family dinner 👨‍👩‍👦")
            : "a short literal marker can match within a longer emoji sequence";
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 17; i++) many.add(settings("text", "marker" + i + ":"));
        AgendaSettings.Style bounded = filteredStyle(many.toArray());
        assert bounded.filters.size() == 16 && bounded.hides("marker15: event") && !bounded.hides("marker16: event");
        assert filteredStyle(settings("mode", "Suffix", "text", "-personal")).hides(String.join("", Collections.nCopies(600, "x")) + "-personal");
        AgendaSettings longRule = AgendaSettings.parse(settings("calendars", Collections.singletonList(filteredCalendar("calendar.family",
            settings("text", String.join("", Collections.nCopies(512, "x")))))));
        assert longRule.calendars.get("calendar.family").hides(String.join("", Collections.nCopies(512, "x")) + " event");

        Map<String, Object> privateAllDay = event("Private: all day", "2026-10-08", "2026-10-09");
        Map<String, Object> privateTimed = event("Private: timed", "2026-10-08T11:00:00-06:00", "2026-10-08T12:00:00-06:00");
        Map<String, Object> publicEvent = event("Public lunch", "2026-10-08T13:00:00-06:00", "2026-10-08T14:00:00-06:00");
        Map<String, Object> workEvent = event("Private: work", "2026-10-08T15:00:00-06:00", "2026-10-08T16:00:00-06:00");
        Object familyRule = filteredCalendar("calendar.family", settings("text", "Private:"));
        Object work = settings("calendar", "calendar.work");
        Map<String, Object> filtered = settings("calendars", Arrays.asList(familyRule, work), "maxEvents", 1);
        Host host = new Host();
        AgendaPlugin plugin = new AgendaPlugin();
        plugin.clock = Clock.fixed(NOW.toInstant(), ZONE);
        plugin.start(host, filtered);
        host.pendingRead.onResult(true, false, null);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", privateAllDay, privateTimed, publicEvent), null);
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work", workEvent), null);
        plugin.execute("preview", Collections.emptyMap());
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", privateAllDay, privateTimed, publicEvent), null);
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work", workEvent), null);
        List<AgendaEvent> visible = cardEvents(host);
        assert visible.size() == 2 && visible.get(0).summary.equals("Public lunch") && visible.get(1).summary.equals("Private: work")
            : "filters apply in preview and only to their own calendar";
        List<String> displayed = rows(visible, AgendaSettings.parse(filtered));
        assert displayed.size() == 2 && displayed.get(1).startsWith("Public lunch |") : "hidden events must not consume Maximum events";
        assert host.status.startsWith("2 events from 2 calendars") : host.status;
        Map<String, Object> unfiltered = settings("calendars", Arrays.asList(settings("calendar", "calendar.family"), work), "maxEvents", 1);
        assert !AgendaSettings.parse(filtered).equals(AgendaSettings.parse(unfiltered));
        plugin.configure(unfiltered);
        assert cardEvents(host).size() == 4 && host.haCalls.isEmpty() : "removing a filter restores cached events without a read";
        plugin.configure(filtered);
        assert cardEvents(host).size() == 2 && host.haCalls.isEmpty() : "adding a filter takes effect immediately";

        // A reply to a read that started with different filters uses the current rules.
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        plugin.configure(unfiltered);
        plugin.configure(filtered);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", privateAllDay, privateTimed, publicEvent), null);
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work", workEvent), null);
        assert cardEvents(host).size() == 2 && host.haCalls.isEmpty();
        int beforeRefusal = host.calls.size();
        host.showBusy = true;
        plugin.configure(unfiltered);
        assert host.calls.size() == beforeRefusal : "a refused redraw that only adds events can keep the old card";
        host.showBusy = false;
        plugin.configure(unfiltered);
        host.showBusy = true;
        plugin.configure(filtered);
        assert host.calls.get(host.calls.size() - 1).equals("hide") : "a refused redraw must remove the stale private events";
        assert host.status.startsWith("2 events from 2 calendars") && !host.status.contains("Showing") : host.status;
        host.showBusy = false;
        plugin.configure(unfiltered);
        assert host.calls.get(host.calls.size() - 1).equals("show") && cardEvents(host).size() == 4
            : "undoing a filter after a privacy hide must restore the original card";
        plugin.configure(filtered);
        assert host.calls.get(host.calls.size() - 1).equals("show") && cardEvents(host).size() == 2;
        plugin.execute("endPreview", Collections.emptyMap());
        plugin.onEvent("ks.screensaver.state", settings("active", true));
        assert cardEvents(host).size() == 2 : "normal screensaver uses the same filters";
        plugin.stop();

        Host empty = new Host();
        AgendaPlugin hidden = new AgendaPlugin();
        hidden.clock = Clock.fixed(NOW.toInstant(), ZONE);
        Map<String, Object> one = settings("calendars", Collections.singletonList(familyRule));
        hidden.start(empty, one);
        empty.pendingRead.onResult(true, false, null);
        empty.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", privateTimed), null);
        hidden.execute("preview", Collections.emptyMap());
        empty.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", privateTimed), null);
        assert empty.calls.isEmpty() : "the default hides a card whose events are all excluded";
        one.put("whenEmpty", "No upcoming events");
        hidden.configure(one);
        assert empty.calls.equals(Arrays.asList("show")) && cardEvents(empty).isEmpty()
            && "No upcoming events".equals(((AgendaCard) empty.factory).emptyMessage);
        empty.callBusy = true;
        hidden.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        assert empty.calls.get(empty.calls.size() - 1).equals("hide") : "filtering cannot turn a failed read into a known-empty agenda";
        hidden.stop();
    }

    static void nowPlayingVisibility() {
        Host host = new Host();
        AgendaPlugin plugin = new AgendaPlugin();
        plugin.clock = Clock.fixed(NOW.toInstant(), ZONE);
        Map<String, Object> appointment = event("Dentist", "2026-10-08T15:00:00-06:00", "2026-10-08T16:00:00-06:00");
        Map<String, Object> clock = settings("view", "clock", "night", false, "widgetsHidden", false, "nowPlaying", false);
        Map<String, Object> player = new HashMap<>(clock);
        player.put("nowPlaying", true);

        // Installing while Now Playing is already open must not flash a card or subscribe its refresh trigger.
        plugin.start(host, family());
        host.appearanceRead.onResult(true, player, null);
        host.pendingRead.onResult(true, true, null);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        assert host.calls.isEmpty() && host.haSubscriptions.isEmpty();

        // The underlying clock view and screensaver state stay the same when the player closes. The card waits for KS to
        // say the screensaver still runs.
        plugin.onEvent("ks.screensaver.appearance", clock);
        assert host.calls.isEmpty() && host.haSubscriptions.isEmpty() : "hidden until KS answers";
        // A new look before the answer (night starting) keeps the hold and asks again; only the newer answer counts.
        PluginHost.CommandCallback first = host.pendingRead;
        Map<String, Object> dusk = new HashMap<>(clock);
        dusk.put("night", true);
        dusk.put("textColor", 0xFFFF0000);
        plugin.onEvent("ks.screensaver.appearance", dusk);
        assert host.calls.isEmpty() && host.pendingRead != first : "still held, asked again";
        first.onResult(true, true, null);
        assert host.calls.isEmpty() : "the older answer is ignored";
        host.pendingRead.onResult(true, true, null);
        assert host.calls.equals(Collections.singletonList("show")) && host.haSubscriptions.contains("refresh");
        int shown = host.calls.size();
        host.appearanceRead.onResult(true, player, null);
        assert host.calls.size() == shown : "an old appearance read cannot hide the restored card";

        // Opening the player hides immediately, even with a calendar read outstanding. Repeated visibility events keep it hidden.
        plugin.onEvent("ks.screensaver.appearance", player);
        assert host.calls.get(host.calls.size() - 1).equals("hide") && host.haSubscriptions.isEmpty();
        int hidden = host.calls.size();
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        plugin.onEvent("ks.screensaver.appearance", player);
        assert host.calls.size() == hidden && host.haCalls.isEmpty();

        plugin.execute("preview", Collections.<String, Object>emptyMap());
        assert host.calls.get(host.calls.size() - 1).equals("show") && host.haSubscriptions.contains("refresh");
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        plugin.execute("endPreview", Collections.<String, Object>emptyMap());
        assert host.calls.get(host.calls.size() - 1).equals("hide") && host.haSubscriptions.isEmpty();

        // Ending Now Playing must not override a Clock that still hides widgets at night.
        Map<String, Object> clearedClock = new HashMap<>(clock);
        clearedClock.put("widgetsHidden", true);
        clearedClock.put("night", true);
        clearedClock.put("textColor", 0xFFFF0000);
        hidden = host.calls.size();
        plugin.onEvent("ks.screensaver.appearance", clearedClock);
        assert host.calls.size() == hidden && host.haCalls.isEmpty();

        // Older KS builds omit the field. They keep the existing screensaver behavior.
        Map<String, Object> legacy = new HashMap<>(clock);
        legacy.remove("nowPlaying");
        plugin.onEvent("ks.screensaver.appearance", legacy);
        host.pendingRead.onResult(true, true, null);
        assert host.calls.get(host.calls.size() - 1).equals("show");
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);

        // A player-only session can end through a null view, just like a cleared Clock or blank screen.
        plugin.onEvent("ks.screensaver.appearance", player);
        hidden = host.calls.size();
        plugin.onEvent("ks.screensaver.appearance", settings("view", null, "night", false, "widgetsHidden", false, "nowPlaying", false));
        assert host.calls.size() == hidden && host.haCalls.isEmpty();
        host.pendingRead.onResult(true, false, null);
        plugin.onEvent("ks.screensaver.state", settings("active", false));
        assert host.calls.size() == hidden && host.haSubscriptions.isEmpty() && host.haCalls.isEmpty();

        // Playback ending a session KS started for the player: KS drops nowPlaying while the view still shows, then
        // clears the view, then says the screensaver ended. The card never comes back on the way.
        plugin.onEvent("ks.screensaver.state", settings("active", true));
        plugin.onEvent("ks.screensaver.appearance", player);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null); // the restart's read
        hidden = host.calls.size();
        plugin.onEvent("ks.screensaver.appearance", clock);
        assert host.calls.size() == hidden && host.haSubscriptions.isEmpty() && host.haCalls.isEmpty() : host.calls;
        PluginHost.CommandCallback ending = host.pendingRead;
        plugin.onEvent("ks.screensaver.appearance", settings("view", null, "night", false, "widgetsHidden", false, "nowPlaying", false));
        assert host.calls.size() == hidden && host.haSubscriptions.isEmpty() : "the hold outlasts a second appearance";
        assert host.pendingRead != ending : "and asks again";
        ending.onResult(true, true, null);
        assert host.calls.size() == hidden && host.haSubscriptions.isEmpty() && host.haCalls.isEmpty() : "the older answer is ignored";
        host.pendingRead.onResult(true, false, null);
        plugin.onEvent("ks.screensaver.state", settings("active", false));
        assert host.calls.size() == hidden && host.haSubscriptions.isEmpty() && host.haCalls.isEmpty();
    }

    /** A calendar HA has no entity for yet keeps its events and backs off, instead of erroring at every refresh. */
    static void missingCalendar() {
        Host host = new Host();
        AgendaPlugin plugin = new AgendaPlugin();
        plugin.clock = Clock.fixed(NOW.toInstant(), ZONE);
        List<Runnable> retries = new ArrayList<>();
        List<Long> delays = new ArrayList<>();
        plugin.later = (task, millis) -> { retries.add(task); delays.add(millis); };
        String notYet = "home_assistant_error: Service call requested response data but did not match any entities";
        Map<String, Object> standup = event("Standup", "2026-10-09T09:00:00-06:00", "2026-10-09T09:15:00-06:00");
        List<Object> two = new ArrayList<>();
        two.add(settings("calendar", "calendar.family"));
        two.add(settings("calendar", "calendar.work"));
        plugin.start(host, settings("calendars", two));
        host.pendingRead.onResult(true, true, null);
        while (!host.haCalls.isEmpty()) {
            String calendar = host.haCalls.keySet().iterator().next();
            host.haCalls.remove(calendar).onResult(true, calendar.equals("calendar.work") ? answer(calendar, standup) : answer(calendar), null);
        }
        assert host.calls.get(host.calls.size() - 1).equals("show");

        // After an HA restart work's entity is gone: its event stays, and it is read again in 30 s, not every refresh.
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        assert host.calls.get(host.calls.size() - 1).equals("show") : "the event already read stays";
        assert host.status.contains("calendar.work: not available in Home Assistant, trying again in 30 s") : host.status;
        assert delays.equals(Collections.singletonList(30_000L)) : delays;
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family")) : "a missing calendar waits for its retry";
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);

        // Each retry reads only the missing calendar; still missing, the wait doubles to 8 min, then is an hour.
        long at = 0;
        for (long wait : new long[] {30, 60, 120, 240, 480}) {
            at += wait;
            plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at).minusMillis(500), ZONE); // half a second early counts
            retries.remove(retries.size() - 1).run();
            assert host.haCalls.keySet().equals(Collections.singleton("calendar.work")) : host.haCalls.keySet();
            host.haCalls.remove("calendar.work").onResult(false, null, notYet);
            assert delays.get(delays.size() - 1) == (wait == 480 ? 3_600_000L : wait * 2000) : wait + " " + delays;
        }
        assert host.status.contains("trying again in 1 h") : host.status;
        // The clock stepping back two hours does not strand it: the next refresh reads it.
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at - 7200), ZONE);
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        assert host.haCalls.containsKey("calendar.work") : "a clock stepped back past the wait counts as due";
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at), ZONE);

        // An HA reconnect reads it at once and starts the waits over.
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "resubscribed"));
        assert host.haCalls.containsKey("calendar.work") : "a reconnect reads a missing calendar at once";
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        assert delays.get(delays.size() - 1) == 30_000L : delays;
        // A retry queued before is stale now and reads nothing.
        int queuedNow = retries.size();
        retries.remove(0).run();
        assert host.haCalls.isEmpty() && retries.size() == queuedNow - 1 : "a stale retry neither reads nor queues another";

        // So does a settings change, and two missing calendars each keep their own fast retries.
        plugin.configure(settings("calendars", two, "days", 5));
        assert host.haCalls.containsKey("calendar.work") : "a settings change reads a missing calendar at once";
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        assert delays.get(delays.size() - 1) == 30_000L && host.status.contains("in 30 s") : "a read before the wait is up keeps the wait: " + delays;
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 20), ZONE);
        int armed = delays.size();
        host.haCalls.remove("calendar.family").onResult(false, null, notYet); // family misses too, 20 s later
        assert delays.size() == armed : "work's earlier retry stays armed; it re-arms for family when it runs: " + delays;
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 30), ZONE);
        retries.remove(retries.size() - 1).run();
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.work")) : host.haCalls.keySet();
        assert delays.get(delays.size() - 1) == 20_000L : "family still gets its own retry: " + delays;
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work", standup), null);
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 50), ZONE);
        retries.remove(retries.size() - 1).run();
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family")) : host.haCalls.keySet();
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert !host.statusError : host.status;

        // Just after HA starts, calendar.get_events may not exist yet: that waits the same way.
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, "service_not_found: Action calendar.get_events not found.");
        assert delays.get(delays.size() - 1) == 30_000L && host.status.contains("trying again in 30 s") : delays + " " + host.status;
        // Due while the card is hidden: the status says it waits for the card, and the read comes when it shows.
        Runnable notFoundRetry = retries.remove(retries.size() - 1);
        plugin.onEvent("ks.screensaver.state", settings("active", false));
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 90), ZONE);
        notFoundRetry.run();
        assert host.haCalls.isEmpty() && host.status.contains("trying again when the agenda shows") : host.status;
        plugin.onEvent("ks.screensaver.state", settings("active", true));
        host.pendingRead.onResult(true, true, null);
        assert host.haCalls.containsKey("calendar.work") : "the read comes when the card shows";
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(true, answer("calendar.work", standup), null);

        // Other errors keep the 10-minute refresh as before, and a later miss starts at 30 s again.
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 120), ZONE);
        retries.remove(retries.size() - 1).run();
        int queuedBefore = retries.size();
        host.haCalls.remove("calendar.work").onResult(false, null, "unknown_error");
        assert retries.size() == queuedBefore;
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        assert host.haCalls.containsKey("calendar.work");
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        assert delays.get(delays.size() - 1) == 30_000L : "a miss after another error starts over: " + delays;

        // Removing a missing calendar forgets its wait: added back after it, a miss starts at 30 s, not 1 min.
        plugin.configure(settings("calendars", Collections.<Object>singletonList(settings("calendar", "calendar.family"))));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 200), ZONE);
        plugin.configure(settings("calendars", two));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        int armedBefore = delays.size();
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        // The retry armed for the removed calendar's old wait is past by the clock (as after the device sleeps): it must not hold this one back.
        assert delays.size() == armedBefore + 1 && delays.get(delays.size() - 1) == 30_000L : "a retry is armed: " + delays;
        assert host.status.contains("calendar.work: not available in Home Assistant, trying again in 30 s") : "a removed calendar's wait is forgotten: " + host.status;

        // A restart forgets the waits too, and the old session's retry does nothing.
        Runnable old = retries.get(retries.size() - 1);
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 260), ZONE);
        plugin.stop();
        host.haSubscriptions.clear(); // KS drops a stopped plugin's subscriptions
        plugin.start(host, settings("calendars", two));
        host.pendingRead.onResult(true, true, null);
        while (!host.haCalls.isEmpty()) {
            String calendar = host.haCalls.keySet().iterator().next();
            host.haCalls.remove(calendar).onResult(false, null, calendar.equals("calendar.work") ? notYet : "unknown_error");
        }
        assert delays.get(delays.size() - 1) == 30_000L && host.status.contains("calendar.work: not available in Home Assistant, trying again in 30 s")
            : "a restart starts the waits over: " + delays + " " + host.status;
        int queuedNow2 = retries.size();
        old.run();
        assert host.haCalls.isEmpty() && retries.size() == queuedNow2 : "the old session's retry does nothing";

        // Due while a refresh is out, and the card hides before it is back: the status says it waits for the card.
        Runnable dueRetry = retries.get(retries.size() - 1);
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 288), ZONE);
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family")) : host.haCalls.keySet();
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 290), ZONE);
        dueRetry.run();
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family")) : "the retry waits for the refresh out";
        plugin.onEvent("ks.screensaver.state", settings("active", false));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert host.haCalls.isEmpty() && host.status.contains("calendar.work: not available in Home Assistant, trying again when the agenda shows")
            : host.status;

        // A reconnect while a read from before it is out: that read's late miss does not keep the calendar from the new read.
        plugin.onEvent("ks.screensaver.state", settings("active", true));
        host.pendingRead.onResult(true, true, null);
        assert host.haCalls.keySet().equals(new HashSet<>(Arrays.asList("calendar.family", "calendar.work"))) : host.haCalls.keySet();
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "resubscribed"));
        host.haCalls.remove("calendar.work").onResult(false, null, notYet);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert host.haCalls.keySet().equals(new HashSet<>(Arrays.asList("calendar.family", "calendar.work")))
            : "the reconnect's read is a full one and includes it: " + host.haCalls.keySet();

        // A full refresh and a missing-only retry both waiting on a read out: the read that follows is the full one.
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, notYet); // due 30 s on
        Runnable workRetry = retries.get(retries.size() - 1);
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 318), ZONE);
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family")) : host.haCalls.keySet();
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event")); // waits: a full read
        plugin.clock = Clock.fixed(NOW.toInstant().plusSeconds(at + 320), ZONE);
        workRetry.run(); // waits too: missing-only
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        assert host.haCalls.keySet().equals(new HashSet<>(Arrays.asList("calendar.family", "calendar.work")))
            : "the waiting full refresh is not narrowed to the missing calendars: " + host.haCalls.keySet();

        // Refused as busy before its wait is up: it is due now, so the next refresh reads it, as the status says.
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family"), null);
        host.haCalls.remove("calendar.work").onResult(false, null, notYet); // waits 1 min
        host.callBusy = true;
        plugin.configure(settings("calendars", two, "days", 6));
        host.callBusy = false;
        assert host.haCalls.isEmpty() && host.status.contains("calendar.work: busy, trying again at the next refresh") : host.status;
        plugin.onEvent("ks.ha.subscription." + AgendaPlugin.REFRESH, settings("type", "event"));
        assert host.haCalls.containsKey("calendar.work") : "the refresh after a busy refusal reads it: " + host.haCalls.keySet();
    }

    static void viewGoneAndAlarm() {
        Host host = new Host();
        AgendaPlugin plugin = new AgendaPlugin();
        plugin.clock = Clock.fixed(NOW.toInstant(), ZONE);
        List<Runnable> retries = new ArrayList<>();
        plugin.later = (task, millis) -> retries.add(task);
        Map<String, Object> appointment = event("Dentist", "2026-10-08T15:00:00-06:00", "2026-10-08T16:00:00-06:00");
        Map<String, Object> dark = settings("view", "clock", "night", true, "textColor", 0xFFFF0000, "backgroundColor", 0xFF000000,
            "widgetsHidden", false, "nowPlaying", false);
        Map<String, Object> gone = settings("view", null, "night", false, "widgetsHidden", false, "nowPlaying", false);
        host.alarmSupported = true;
        plugin.start(host, family());
        host.alarmRead.onResult(true, settings("phase", "idle"), null);
        host.appearanceRead.onResult(true, dark, null);
        host.pendingRead.onResult(true, true, null);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null); // start's read
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null); // the show's
        assert host.calls.get(host.calls.size() - 1).equals("show") && ((AgendaCard) host.factory).night != null && host.haCalls.isEmpty();

        // Dismissing a night Clock that shows its widgets: the view goes first, with the night colors. The card hides
        // then, with no redraw in day colors, and stays hidden through the end.
        int drawn = host.calls.size();
        plugin.onEvent("ks.screensaver.appearance", gone);
        assert host.calls.size() == drawn + 1 && host.calls.get(drawn).equals("hide") && host.haSubscriptions.isEmpty() : host.calls;
        host.pendingRead.onResult(true, false, null);
        plugin.onEvent("ks.screensaver.state", settings("active", false));
        assert host.calls.size() == drawn + 1 && host.haCalls.isEmpty() : host.calls + " " + host.haCalls.keySet();

        // A schedule turning the Clock into Dim drops the view too: KS says the screensaver still runs, so it comes back.
        plugin.onEvent("ks.screensaver.state", settings("active", true));
        plugin.onEvent("ks.screensaver.appearance", dark);
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        plugin.onEvent("ks.screensaver.appearance", gone);
        assert host.calls.get(host.calls.size() - 1).equals("hide");
        host.pendingRead.onResult(true, true, null);
        assert host.calls.get(host.calls.size() - 1).equals("show") && ((AgendaCard) host.factory).night == null : "Dim has no night colors";
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        int shown = host.calls.size();
        plugin.onEvent("ks.screensaver.appearance", gone);
        assert host.calls.size() == shown : "no view to lose";

        // An alarm showing on the screensaver hides it, and it comes back once KS says it still runs.
        Map<String, Object> clock = settings("view", "clock", "night", false, "widgetsHidden", false, "nowPlaying", false);
        plugin.onEvent("ks.screensaver.appearance", clock);
        plugin.onEvent("ks.alarm.state", settings("phase", "ringing"));
        assert host.calls.get(host.calls.size() - 1).equals("hide") && host.haSubscriptions.isEmpty();
        plugin.onEvent("ks.alarm.state", settings("phase", "idle"));
        assert host.calls.get(host.calls.size() - 1).equals("hide");
        host.pendingRead.onResult(true, true, null);
        assert host.calls.get(host.calls.size() - 1).equals("show") && host.haSubscriptions.contains("refresh");
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);

        // A retry waiting when the plugin stops sends nothing.
        plugin.onEvent("ks.alarm.state", settings("phase", "ringing"));
        host.saverBusy = true;
        plugin.onEvent("ks.alarm.state", settings("phase", "idle"));
        host.saverBusy = false;
        PluginHost.CommandCallback before = host.pendingRead;
        plugin.stop();
        retries.remove(0).run();
        assert host.pendingRead == before && retries.isEmpty() : "no read after stop";
    }
    static void kioskAlarms() {
        Host host = new Host();
        host.alarmSupported = true;
        AgendaPlugin plugin = new AgendaPlugin();
        List<Runnable> retries = new ArrayList<>();
        plugin.later = (task, millis) -> retries.add(task);
        plugin.start(host, family());
        Map<String, Object> appointment = event("Dentist", "2099-10-08T15:00:00-06:00", "2099-10-08T16:00:00-06:00");
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        host.pendingRead.onResult(false, null, "timeout");
        assert retries.size() == 1;
        retries.remove(0).run();
        host.pendingRead.onResult(true, true, null);
        assert host.calls.isEmpty() : "keep an already ringing alarm clear before its snapshot arrives";
        assert host.status.equals("Waiting for Kiosk Satellite to report its alarm state.");
        host.alarmRead.onResult(true, settings("phase", "ringing"), null);
        assert host.calls.isEmpty() : "a ringing startup snapshot suppresses normal cards";
        plugin.execute("preview", Collections.emptyMap());
        assert host.calls.contains("show");
        plugin.execute("endPreview", Collections.emptyMap());
        assert host.calls.get(host.calls.size() - 1).equals("hide");
        plugin.onEvent("ks.alarm.state", settings("phase", "snoozed"));
        PluginHost.CommandCallback snooze = host.pendingRead;
        plugin.onEvent("ks.alarm.state", settings("phase", "sunrise"));
        snooze.onResult(true, true, null);
        int hidden = host.calls.size();
        plugin.onEvent("ks.alarm.state", settings("phase", "ringing"));
        plugin.onEvent("ks.screensaver.appearance", settings("view", "clock"));
        assert host.calls.size() == hidden && host.calls.get(hidden - 1).equals("hide");
        plugin.onEvent("ks.screensaver.appearance", settings("view", "clock", "nowPlaying", true));
        plugin.onEvent("ks.alarm.state", settings("phase", "idle"));
        assert host.calls.size() == hidden && host.pendingRead == snooze : "player still owns the screen";
        plugin.onEvent("ks.screensaver.appearance", settings("view", "clock"));
        host.pendingRead.onResult(false, null, "timeout");
        assert host.calls.size() == hidden && retries.size() == 1;
        retries.remove(0).run();
        host.pendingRead.onResult(true, true, null);
        assert host.calls.get(host.calls.size() - 1).equals("show");
        plugin.stop();

        Host late = new Host();
        late.alarmSupported = true;
        late.alarmBusy = true;
        AgendaPlugin racing = new AgendaPlugin();
        racing.later = (task, millis) -> retries.add(task);
        racing.start(late, family());
        assert retries.size() == 1 && late.alarmRead == null;
        late.alarmBusy = false;
        retries.remove(0).run();
        late.alarmRead.onResult(false, null, "timeout");
        assert retries.size() == 1;
        retries.remove(0).run();
        racing.onEvent("ks.alarm.state", settings("phase", "sunrise"));
        late.alarmRead.onResult(true, settings("phase", "idle"), null);
        racing.onEvent("ks.screensaver.state", settings("active", true));
        late.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        assert late.calls.isEmpty() && retries.isEmpty() : "the older snapshot cannot clear sunrise";
        racing.stop();

        // The alarm ends before the startup screensaver snapshot returns.
        Host releasing = new Host();
        releasing.alarmSupported = true;
        AgendaPlugin release = new AgendaPlugin();
        release.start(releasing, family());
        releasing.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", appointment), null);
        PluginHost.CommandCallback startup = releasing.pendingRead;
        releasing.alarmRead.onResult(true, settings("phase", "ringing"), null);
        release.onEvent("ks.alarm.state", settings("phase", "idle"));
        assert releasing.pendingRead != startup : "a fresh read must confirm the alarm's screensaver is still running";
        startup.onResult(true, true, null);
        releasing.pendingRead.onResult(true, false, null);
        assert releasing.calls.isEmpty() : "the startup snapshot cannot restore the card on the dashboard";
        release.stop();

        // Appearance + screensaver + six calendars fill KS before the alarm read gets its turn.
        Host full = new Host();
        full.alarmSupported = true;
        full.enforceStartupBudget = true;
        AgendaPlugin six = new AgendaPlugin();
        six.later = (task, millis) -> retries.add(task);
        List<Object> calendars = new ArrayList<>();
        for (int i = 0; i < 6; i++) calendars.add(settings("calendar", "calendar.c" + i));
        six.start(full, settings("calendars", calendars));
        assert full.pendingRequests == 8 && full.haCalls.size() == 6 && full.alarmRead == null && retries.size() == 1;
        full.haCalls.remove("calendar.c0").onResult(true, answer("calendar.c0"), null);
        retries.remove(0).run();
        assert full.pendingRequests == 8 && full.alarmRead != null && retries.isEmpty();
        six.stop();
    }

    static Map<String, Object> chip(String entity, String name, String color, boolean hidden) {
        return settings("entity", entity, "name", name, "color", color, "person", null, "hidden", hidden);
    }

    /** getCalendars' answer, which calendars.state also carries. */
    static Map<String, Object> chips(Map<?, ?>... calendars) {
        return settings("calendars", Arrays.asList((Object[]) calendars));
    }

    static Map<String, Object> fromKiosk(Object... rows) {
        return settings("source", "The kiosk's calendars", "calendars", Arrays.asList(rows));
    }

    static AgendaPlugin kioskPlugin(List<Runnable> retries) {
        AgendaPlugin plugin = new AgendaPlugin();
        plugin.clock = Clock.fixed(NOW.toInstant(), ZONE);
        plugin.later = (task, millis) -> retries.add(task);
        return plugin;
    }

    static Map<String, AgendaSettings.Style> cardCalendars(Host host) {
        return ((AgendaCard) host.factory).calendars;
    }

    static List<String> summaries(Host host) {
        List<String> out = new ArrayList<>();
        for (AgendaEvent event : cardEvents(host)) out.add(event.summary);
        return out;
    }

    static void kioskCalendars() {
        Map<String, Object> dentist = event("Dentist", "2026-10-08T15:00:00-06:00", "2026-10-08T16:00:00-06:00");
        Map<String, Object> soccer = event("Soccer", "2026-10-08T17:00:00-06:00", "2026-10-08T18:00:00-06:00");
        Map<String, Object> secret = event("Private: doctor", "2026-10-08T12:00:00-06:00", "2026-10-08T13:00:00-06:00");
        List<Runnable> retries = new ArrayList<>();
        assert !AgendaSettings.parse(family()).kioskCalendars && AgendaSettings.parse(fromKiosk()).kioskCalendars;

        // Six rows and KS's full budget: before the kiosk answers, nothing from the rows is read or shown.
        Host full = new Host();
        full.enforceStartupBudget = true;
        full.alarmSupported = true;
        AgendaPlugin six = kioskPlugin(retries);
        List<Object> rows = new ArrayList<>();
        for (int i = 0; i < 6; i++) rows.add(settings("calendar", "calendar.c" + i, "name", "Row " + i, "color", "#000000"));
        ((Map<String, Object>) rows.get(1)).put("icon", "mdi:lock");
        ((Map<String, Object>) rows.get(1)).put("filters", Collections.singletonList(settings("mode", "Prefix", "text", "Private:")));
        six.start(full, fromKiosk(rows.toArray()));
        assert full.subscriptions.containsAll(Arrays.asList("calendars.state", "user.state")) : full.subscriptions;
        assert full.commands.equals(Collections.singletonList("getCalendars {}")) && full.haCalls.isEmpty() : full.commands;
        assert full.status.equals("Reading the kiosk's calendars…") && !full.statusError : full.status;
        assert full.sent.get(full.sent.size() - 1).equals("getCalendars") && full.sent.contains("getAlarmState") : "the read goes last: " + full.sent;
        assert full.calls.isEmpty() && full.haCalls.isEmpty() && six.calendars().isEmpty() : "no rows before the answer";
        // Its answer comes first, with the other start reads out: KS order, a hidden chip left out, the first 6 of the 7.
        // Only four reads fit beside them; the other two go as soon as reads come back, not at the next refresh.
        List<Map<?, ?>> kiosk = new ArrayList<>();
        kiosk.add(chip("calendar.c7", "Seven", "#070707", false));
        kiosk.add(chip("calendar.c6", "Six", "#060606", true));
        for (int i = 5; i >= 0; i--) kiosk.add(chip("calendar.c" + i, "Chip " + i, "#00000" + i, false));
        full.commandCallbacks.get("getCalendars").onResult(true, chips(kiosk.toArray(new Map<?, ?>[0])), null);
        assert new ArrayList<>(full.haCalls.keySet()).equals(Arrays.asList("calendar.c7", "calendar.c5", "calendar.c4", "calendar.c3")) : full.haCalls.keySet();
        full.appearanceRead.onResult(true, settings("view", "clock"), null);
        full.alarmRead.onResult(true, settings("phase", "idle"), null);
        Set<String> read = new HashSet<>();
        for (int pass = 0; pass < 2; pass++) {
            // The screensaver read last, so its own read cannot stand in for the retry.
            if (pass == 1) full.pendingRead.onResult(true, true, null);
            while (!full.haCalls.isEmpty()) {
                String calendar = full.haCalls.keySet().iterator().next();
                read.add(calendar);
                full.haCalls.remove(calendar).onResult(true, answer(calendar, calendar.equals("calendar.c1") ? secret : dentist), null);
            }
            if (pass == 0) assert read.size() == 6 : "refused reads go once the others are back: " + read;
        }
        assert read.equals(new HashSet<>(Arrays.asList("calendar.c7", "calendar.c5", "calendar.c4", "calendar.c3", "calendar.c2", "calendar.c1"))) : read;
        assert !full.status.contains("busy") && !full.statusError : full.status;
        assert !full.calls.isEmpty() && !full.calls.contains("hide") : full.calls;
        Map<String, AgendaSettings.Style> drawn = cardCalendars(full);
        assert new ArrayList<>(drawn.keySet()).equals(Arrays.asList("calendar.c7", "calendar.c5", "calendar.c4", "calendar.c3", "calendar.c2", "calendar.c1"));
        AgendaSettings.Style seven = drawn.get("calendar.c7"), five = drawn.get("calendar.c5"), one = drawn.get("calendar.c1");
        assert seven.name.equals("Seven") && seven.color.equals("#070707") && seven.icon.isEmpty() : "the chip's name and color";
        assert five.name.equals("Row 5") && five.color.equals("#000005") : "a row's name, never its color";
        assert one.icon.equals("mdi:lock") && one.hides("Private: doctor") : "a row's icon and filters";
        assert !summaries(full).contains("Private: doctor") && summaries(full).size() == 5 : summaries(full);
        assert full.status.equals("5 events from 6 of 7 calendars from Kiosk Satellite. Showing.") : full.status;
        six.stop();

        // No rows: chip names and colors, an event beating an older read, adds, removals and color changes.
        Host host = new Host();
        AgendaPlugin plugin = kioskPlugin(retries);
        plugin.start(host, fromKiosk());
        host.pendingRead.onResult(true, true, null);
        PluginHost.CommandCallback first = host.commandCallbacks.get("getCalendars");
        first.onResult(true, chips(chip("calendar.a", "Alice", "#FF0000", false), chip("calendar.b", "Bob", "#0000FF", false)), null);
        host.haCalls.remove("calendar.a").onResult(true, answer("calendar.a", dentist), null);
        host.haCalls.remove("calendar.b").onResult(true, answer("calendar.b", soccer), null);
        assert !host.calls.contains("hide") && summaries(host).equals(Arrays.asList("Dentist", "Soccer"));
        assert cardCalendars(host).get("calendar.b").name.equals("Bob") && cardCalendars(host).get("calendar.a").color.equals("#FF0000");
        assert host.status.equals("2 events from 2 calendars from Kiosk Satellite. Showing.") : host.status;
        // A color change redraws without reading.
        int before = host.calls.size();
        plugin.onEvent("ks.calendars.state", chips(chip("calendar.a", "Alice", "#00FF00", false), chip("calendar.b", "Bob", "#0000FF", false)));
        assert host.calls.size() == before + 1 && host.haCalls.isEmpty() && cardCalendars(host).get("calendar.a").color.equals("#00FF00");
        // A profile switch whose read fails takes the last profile's calendars off at once, then tries again.
        plugin.onEvent("ks.user.state", settings("id", "guest", "isGuest", true));
        host.commandCallbacks.get("getCalendars").onResult(false, null, "timeout");
        assert host.calls.get(host.calls.size() - 1).equals("hide") && plugin.calendars().isEmpty() && retries.size() == 1 : host.calls;
        assert host.status.equals("Reading the kiosk's calendars…") : host.status;
        retries.remove(0).run();
        host.commandCallbacks.get("getCalendars").onResult(true, chips(chip("calendar.a", "Alice", "#00FF00", false), chip("calendar.b", "Bob", "#0000FF", false)), null);
        host.haCalls.remove("calendar.a").onResult(true, answer("calendar.a", dentist), null);
        host.haCalls.remove("calendar.b").onResult(true, answer("calendar.b", soccer), null);
        assert host.calls.get(host.calls.size() - 1).equals("show") && summaries(host).equals(Arrays.asList("Dentist", "Soccer"));
        // A retry from before an event does nothing: the event already brought the list.
        plugin.onEvent("ks.user.state", settings("id", "sam"));
        host.commandCallbacks.get("getCalendars").onResult(false, null, "timeout");
        plugin.onEvent("ks.calendars.state", chips(chip("calendar.a", "Alice", "#00FF00", false), chip("calendar.b", "Bob", "#0000FF", false)));
        host.haCalls.remove("calendar.a").onResult(true, answer("calendar.a", dentist), null);
        host.haCalls.remove("calendar.b").onResult(true, answer("calendar.b", soccer), null);
        int sentBefore = host.commands.size();
        retries.remove(0).run();
        assert host.commands.size() == sentBefore && retries.isEmpty() : "a stale retry sends nothing";
        // A payload it cannot read asks instead, and does not void a read already out.
        plugin.onEvent("ks.user.state", settings("id", "sam"));
        PluginHost.CommandCallback outstanding = host.commandCallbacks.get("getCalendars");
        plugin.onEvent("ks.calendars.state", settings("calendars", "garbled"));
        assert host.commands.size() == sentBefore + 2 && plugin.calendars().size() == 2 : host.commands;
        outstanding.onResult(true, chips(chip("calendar.a", "Alice", "#00FF00", false), chip("calendar.b", "Bob", "#0000FF", false),
            chip("calendar.c", "Cara", "#FFFF00", false)), null);
        assert host.haCalls.containsKey("calendar.c") : "the read out before the garbled event still counts";
        for (String calendar : new ArrayList<>(host.haCalls.keySet())) host.haCalls.remove(calendar).onResult(true, answer(calendar, calendar.equals("calendar.b") ? soccer : dentist), null);
        host.commandCallbacks.get("getCalendars").onResult(true, chips(chip("calendar.a", "Alice", "#00FF00", false), chip("calendar.b", "Bob", "#0000FF", false)), null);
        assert host.haCalls.isEmpty() && plugin.calendars().size() == 2 && host.calls.get(host.calls.size() - 1).equals("show");
        // A profile switch reads again; an event that comes first wins over that older read.
        int asked = host.commands.size();
        plugin.onEvent("ks.user.state", settings("id", "guest", "isGuest", true));
        assert host.commands.size() == asked + 1 : "user.state reads getCalendars again";
        PluginHost.CommandCallback older = host.commandCallbacks.get("getCalendars");
        plugin.onEvent("ks.calendars.state", chips(chip("calendar.a", "Alice", "#00FF00", false), chip("calendar.b", "Bob", "#0000FF", false),
            chip("calendar.c", "Cara", "#FFFF00", false)));
        assert host.haCalls.keySet().containsAll(Arrays.asList("calendar.a", "calendar.b", "calendar.c")) : "an added calendar reads";
        older.onResult(true, chips(chip("calendar.a", "Alice", "#00FF00", false)), null);
        assert plugin.calendars().size() == 3 : "the older read must not undo the event";
        // Removals take their events off at once, with reads still out, and read nothing.
        int shows = host.calls.size();
        plugin.onEvent("ks.calendars.state", chips(chip("calendar.a", "Alice", "#00FF00", false)));
        assert host.calls.size() == shows + 1 && summaries(host).equals(Collections.singletonList("Dentist")) : summaries(host);
        host.haCalls.remove("calendar.b").onResult(true, answer("calendar.b", soccer), null);
        assert summaries(host).equals(Collections.singletonList("Dentist")) : "a removed calendar's late read stays out";
        plugin.onEvent("ks.calendars.state", chips(chip("calendar.a", "Alice", "#00FF00", true)));
        assert host.calls.get(host.calls.size() - 1).equals("hide") && host.haCalls.size() == 2 : host.calls;
        assert host.status.startsWith("Kiosk Satellite shows no calendars.") : host.status;
        host.haCalls.remove("calendar.a").onResult(true, answer("calendar.a", dentist), null);
        host.haCalls.remove("calendar.c").onResult(true, answer("calendar.c", dentist), null);
        assert host.calls.get(host.calls.size() - 1).equals("hide") : "a late read cannot bring a hidden calendar back";

        // Turning the source off unsubscribes and reads the rows; on again starts over and ignores a read from before.
        plugin.onEvent("ks.calendars.state", chips(chip("calendar.a", "Alice", "#00FF00", false)));
        host.haCalls.remove("calendar.a").onResult(true, answer("calendar.a", dentist), null);
        plugin.onEvent("ks.user.state", settings("id", "sam"));
        PluginHost.CommandCallback stale = host.commandCallbacks.get("getCalendars");
        plugin.configure(family());
        assert !host.subscriptions.contains("calendars.state") && !host.subscriptions.contains("user.state");
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family")) && plugin.calendars().keySet().equals(Collections.singleton("calendar.family"));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", soccer), null);
        assert summaries(host).equals(Collections.singletonList("Soccer"));
        Map<String, Object> on = fromKiosk(settings("calendar", "calendar.family"));
        plugin.configure(on);
        assert host.subscriptions.contains("calendars.state") && plugin.calendars().isEmpty() && host.calls.get(host.calls.size() - 1).equals("hide");
        assert host.status.equals("Reading the kiosk's calendars…") : host.status;
        stale.onResult(true, chips(chip("calendar.a", "Alice", "#00FF00", false)), null);
        assert plugin.calendars().isEmpty() && host.haCalls.isEmpty() : "a read from before turning off is stale";
        host.commandCallbacks.get("getCalendars").onResult(true, chips(chip("calendar.family", "Family", "#123456", false)), null);
        assert host.haCalls.keySet().equals(Collections.singleton("calendar.family"));
        host.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", soccer), null);
        assert cardCalendars(host).get("calendar.family").name.equals("Family") && cardCalendars(host).get("calendar.family").color.equals("#123456");

        // A failed or busy read retries with backoff and never falls back to the rows.
        host.commandsBusy = true;
        plugin.onEvent("ks.user.state", settings("id", "sam"));
        host.commandsBusy = false;
        assert retries.size() == 1;
        retries.remove(0).run();
        host.commandCallbacks.get("getCalendars").onResult(false, null, "timeout");
        assert retries.size() == 1 && host.subscriptions.contains("calendars.state") && plugin.calendars().isEmpty() : "cleared, never the rows";
        assert host.status.equals("Reading the kiosk's calendars…") : host.status;
        // stop() leaves the subscriptions to KS, and a retry after it sends nothing.
        asked = host.commands.size();
        plugin.stop();
        assert host.subscriptions.contains("calendars.state") && host.subscriptions.contains("user.state") : "stop does not unsubscribe";
        // start() resets: the old list is gone until the new host answers, and the old host's retry stays quiet.
        Host again = new Host();
        plugin.start(again, on);
        assert plugin.calendars().isEmpty() && again.commands.equals(Collections.singletonList("getCalendars {}"));
        retries.remove(0).run();
        assert host.commands.size() == asked && again.commands.size() == 1 : "no read on the old host after stop";
        again.commandCallbacks.get("getCalendars").onResult(false, null, "timeout");
        assert retries.size() == 1;
        retries.remove(0).run();
        again.commandCallbacks.get("getCalendars").onResult(true, chips(chip("calendar.family", "Family", "#123456", false)), null);
        assert again.haCalls.keySet().equals(Collections.singleton("calendar.family"));
        plugin.stop();

        // A restart on the same object after a session that showed the rows draws nothing before the kiosk answers.
        Host shownHost = new Host();
        AgendaPlugin reused = kioskPlugin(retries);
        reused.start(shownHost, family());
        shownHost.pendingRead.onResult(true, true, null);
        shownHost.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert shownHost.calls.equals(Collections.singletonList("show"));
        reused.stop();
        Host fresh = new Host();
        reused.start(fresh, fromKiosk(settings("calendar", "calendar.family")));
        fresh.pendingRead.onResult(true, true, null);
        assert fresh.calls.isEmpty() && fresh.haCalls.isEmpty() && fresh.status.equals("Reading the kiosk's calendars…") : fresh.calls + " " + fresh.status;
        fresh.commandCallbacks.get("getCalendars").onResult(true, chips(chip("calendar.family", "Family", "#123456", false)), null);
        assert fresh.haCalls.keySet().equals(Collections.singleton("calendar.family")) : "pending starts over too";
        assert fresh.calls.isEmpty() : "the last session's answers do not show before this one's read";
        reused.stop();
        // Nor does the last session's screensaver state: the card waits for this session's read.
        Host third = new Host();
        reused.start(third, family());
        third.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert third.calls.isEmpty() : third.calls;
        reused.stop();
        // Nor the last session's kiosk list: a profile may have changed while stopped.
        Host fourth = new Host();
        reused.start(fourth, fromKiosk());
        fourth.commandCallbacks.get("getCalendars").onResult(true, chips(chip("calendar.a", "Alice", "#FF0000", false)), null);
        reused.stop();
        reused.start(new Host(), fromKiosk());
        assert reused.calendars().isEmpty() : "the old list is gone until KS answers";
        reused.stop();

        // KS stays full: a batch it turns partly away is tried again once when the reads are back, not back to back.
        Host packed = new Host();
        packed.enforceStartupBudget = true;
        packed.alarmSupported = true;
        AgendaPlugin crowdedReads = kioskPlugin(retries);
        List<Object> sixRows = new ArrayList<>();
        for (int i = 0; i < 6; i++) sixRows.add(settings("calendar", "calendar.c" + i));
        crowdedReads.start(packed, settings("calendars", sixRows));
        for (int i = 0; i < 6; i++) packed.haCalls.remove("calendar.c" + i).onResult(true, answer("calendar.c" + i, dentist), null);
        retries.remove(0).run(); // the alarm read takes a third slot, and it, appearance and the screensaver read stay out
        assert packed.pendingRequests == 3 && retries.isEmpty();
        crowdedReads.configure(settings("calendars", sixRows, "days", 7));
        int reads = 0;
        while (!packed.haCalls.isEmpty() && reads < 50) {
            String calendar = packed.haCalls.keySet().iterator().next();
            reads++;
            packed.haCalls.remove(calendar).onResult(true, answer(calendar, dentist), null);
        }
        assert reads < 15 && packed.status.contains("busy") : reads + " reads, " + packed.status;
        // A new settings change while the busy retry waits gets a retry of its own.
        crowdedReads.configure(settings("calendars", sixRows, "days", 6));
        crowdedReads.configure(settings("calendars", sixRows, "days", 5));
        int renewed = 0;
        while (!packed.haCalls.isEmpty() && renewed < 50) {
            String calendar = packed.haCalls.keySet().iterator().next();
            renewed++;
            packed.haCalls.remove(calendar).onResult(true, answer(calendar, dentist), null);
        }
        assert renewed > 9 && renewed < 20 : renewed + " reads: the later change must not inherit the spent retry";
        crowdedReads.stop();

        // A busy retry dropped because the card went does not use up the retry of the next refused batch.
        Host dropped = new Host();
        dropped.enforceStartupBudget = true;
        dropped.alarmSupported = true;
        AgendaPlugin drops = kioskPlugin(retries);
        drops.start(dropped, settings("calendars", sixRows));
        for (int i = 0; i < 6; i++) dropped.haCalls.remove("calendar.c" + i).onResult(true, answer("calendar.c" + i, dentist), null);
        retries.remove(0).run(); // the alarm read: it, appearance and the screensaver read stay out
        drops.onEvent("ks.alarm.state", settings("phase", "idle"));
        drops.onEvent("ks.screensaver.state", settings("active", true)); // the refresh trigger takes a fourth slot
        assert dropped.haCalls.size() == 4 : dropped.haCalls.keySet();
        drops.onEvent("ks.screensaver.state", settings("active", false));
        for (String calendar : new ArrayList<>(dropped.haCalls.keySet())) dropped.haCalls.remove(calendar).onResult(true, answer(calendar, dentist), null);
        assert dropped.haCalls.isEmpty() : "hidden, the queued retry is dropped";
        drops.configure(settings("calendars", sixRows, "days", 7));
        int againReads = 0;
        while (!dropped.haCalls.isEmpty() && againReads < 50) {
            String calendar = dropped.haCalls.keySet().iterator().next();
            againReads++;
            dropped.haCalls.remove(calendar).onResult(true, answer(calendar, dentist), null);
        }
        assert againReads > 4 && againReads < 15 : againReads + " reads";
        drops.stop();

        // Callbacks and retries from a stopped session do nothing in the next one on the same object.
        Host session1 = new Host();
        session1.alarmSupported = true;
        session1.alarmBusy = true;
        AgendaPlugin twice = kioskPlugin(retries);
        twice.start(session1, family());
        PluginHost.CommandCallback oldRead = session1.haCalls.remove("calendar.family");
        assert retries.size() == 1;
        twice.stop();
        Host session2 = new Host();
        session2.alarmSupported = true;
        twice.start(session2, family());
        PluginHost.CommandCallback ownAlarm = session2.alarmRead;
        session1.alarmBusy = false;
        retries.remove(0).run();
        assert session1.alarmRead == null && retries.isEmpty() : "session 1's alarm retry stays quiet";
        oldRead.onResult(true, answer("calendar.family", dentist), null);
        twice.configure(settings("calendars", Collections.singletonList(settings("calendar", "calendar.family")), "days", 5));
        assert session2.haCalls.size() == 1 : "a late session 1 answer must not count against session 2's reads";
        session2.pendingRead.onResult(true, true, null);
        session2.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        session2.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert session2.calls.isEmpty() && session2.status.equals("Waiting for Kiosk Satellite to report its alarm state.") : session2.status;
        ownAlarm.onResult(true, settings("phase", "idle"), null);
        assert !session2.calls.isEmpty() : "session 2's own alarm answer shows the card";
        twice.stop();
        Host first1 = new Host();
        first1.alarmSupported = true;
        twice.start(first1, family());
        PluginHost.CommandCallback firstAlarm = first1.alarmRead;
        twice.stop();
        Host second1 = new Host();
        second1.alarmSupported = true;
        twice.start(second1, family());
        firstAlarm.onResult(true, settings("phase", "idle"), null);
        second1.pendingRead.onResult(true, true, null);
        second1.haCalls.remove("calendar.family").onResult(true, answer("calendar.family", dentist), null);
        assert second1.calls.isEmpty() : "session 1's alarm answer cannot clear session 2's wait";
        twice.stop();

        // A busy subscribe tries again later; turned off in between, the retry does nothing.
        Host offAgain = new Host();
        offAgain.calendarsBusy = 1;
        AgendaPlugin toggled = kioskPlugin(retries);
        toggled.start(offAgain, fromKiosk());
        assert retries.size() == 1 : "a busy subscribe is tried again";
        toggled.configure(family());
        retries.remove(0).run();
        assert !offAgain.subscriptions.contains("calendars.state") && offAgain.commands.isEmpty() && retries.isEmpty();
        toggled.stop();
        // Busy, then unknown on the retry: the rows, read and reported then.
        Host mixed = new Host();
        mixed.calendarsBusy = 1;
        AgendaPlugin fallback = kioskPlugin(retries);
        fallback.start(mixed, fromKiosk(settings("calendar", "calendar.family")));
        assert mixed.haCalls.isEmpty();
        mixed.noCalendars = true;
        retries.remove(0).run();
        assert mixed.haCalls.keySet().equals(Collections.singleton("calendar.family")) && mixed.status.startsWith("The kiosk's calendars need") : mixed.status;
        fallback.stop();
        // A busy user.state subscribe tries again.
        Host userLater = new Host();
        userLater.userBusy = 1;
        AgendaPlugin profiles = kioskPlugin(retries);
        profiles.start(userLater, fromKiosk());
        assert userLater.subscriptions.contains("calendars.state") && !userLater.subscriptions.contains("user.state") && retries.size() == 1;
        retries.remove(0).run();
        assert userLater.subscriptions.contains("user.state") && retries.isEmpty();
        profiles.stop();
        // A calendars.state event while that retry waits does not cancel it.
        Host userEvent = new Host();
        userEvent.userBusy = 1;
        AgendaPlugin profilesEvent = kioskPlugin(retries);
        profilesEvent.start(userEvent, fromKiosk());
        profilesEvent.onEvent("ks.calendars.state", chips(chip("calendar.a", "Alice", "#FF0000", false)));
        assert retries.size() == 1;
        retries.remove(0).run();
        assert userEvent.subscriptions.contains("user.state") : "the user.state retry outlives a calendars.state event";
        profilesEvent.stop();

        // A busy subscribe tries again later.
        Host crowded = new Host();
        crowded.calendarsBusy = 1;
        AgendaPlugin waiting = kioskPlugin(retries);
        waiting.start(crowded, fromKiosk());
        assert !crowded.subscriptions.contains("calendars.state") && crowded.commands.isEmpty() && retries.size() == 1;
        retries.remove(0).run();
        assert crowded.subscriptions.contains("calendars.state") && crowded.commands.equals(Collections.singletonList("getCalendars {}"));
        waiting.stop();

        // KS 2026.12.16 and older: the rows, with a note. KS up to 2026.12.27 has no user.state, which is fine.
        Host old = new Host();
        old.noCalendars = true;
        AgendaPlugin legacy = kioskPlugin(retries);
        legacy.start(old, fromKiosk(settings("calendar", "calendar.family")));
        assert old.commands.isEmpty() && old.haCalls.keySet().equals(Collections.singleton("calendar.family")) && retries.isEmpty();
        assert old.status.startsWith("The kiosk's calendars need Kiosk Satellite after 2026.12.16; showing the calendars chosen below. Reading calendars.") : old.status;
        legacy.stop();
        Host noUser = new Host();
        noUser.noUser = true;
        AgendaPlugin noProfiles = kioskPlugin(retries);
        noProfiles.start(noUser, fromKiosk());
        assert noUser.subscriptions.contains("calendars.state") && !noUser.subscriptions.contains("user.state") && noUser.commands.size() == 1;
        noProfiles.stop();
    }

}
