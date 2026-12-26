package me.hapke.inkside;

import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * The device's calendar, for extensions whose manifest asks for "calendar"
 * ({@code inkside.calendar} in their script, see docs/extensions.md).
 */
final class ExtensionCalendar {
    private ExtensionCalendar() {}

    /**
     * The calendars an event can be added to: [{id, name, account, primary, events, default}].
     * {@code default} marks the one an event without a calendar goes to: the primary calendar
     * of the account in use (with several Google accounts, the first primary one was often an
     * account nobody looks at, so events "never showed" in the Google calendar).
     */
    static JSONArray list(Context ctx) throws Exception {
        JSONArray out = new JSONArray();
        String[] cols = {
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.ACCOUNT_NAME,
                CalendarContract.Calendars.IS_PRIMARY,
        };
        String where = CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL + " >= " + CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR
                + " AND " + CalendarContract.Calendars.VISIBLE + " = 1";
        try (Cursor c = ctx.getContentResolver().query(CalendarContract.Calendars.CONTENT_URI, cols, where, null, null)) {
            while (c != null && c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("name", c.getString(1) == null ? "" : c.getString(1));
                o.put("account", c.getString(2) == null ? "" : c.getString(2));
                o.put("primary", c.getInt(3) == 1);
                o.put("events", eventCount(ctx, c.getLong(0)));
                out.put(o);
            }
        }
        int best = -1;
        for (int i = 0; i < out.length(); i++) {
            JSONObject o = out.getJSONObject(i);
            if (best < 0 || better(o, out.getJSONObject(best))) best = i;
        }
        if (best >= 0) out.getJSONObject(best).put("default", true);
        return out;
    }

    /** Primary over not; then the one with more events around today (the calendar actually used). */
    private static boolean better(JSONObject a, JSONObject b) {
        boolean pa = a.optBoolean("primary", false), pb = b.optBoolean("primary", false);
        if (pa != pb) return pa;
        return a.optInt("events", 0) > b.optInt("events", 0);
    }

    private static int eventCount(Context ctx, long calendarId) {
        // Only the months around today: a calendar of term dates or holidays piles up old
        // entries, the one in use has the coming weeks in it.
        long now = System.currentTimeMillis(), span = 120L * 24 * 3600 * 1000;
        try (Cursor c = ctx.getContentResolver().query(CalendarContract.Events.CONTENT_URI,
                new String[]{CalendarContract.Events._ID},
                CalendarContract.Events.CALENDAR_ID + " = ? AND " + CalendarContract.Events.DELETED + " = 0 AND "
                        + CalendarContract.Events.DTSTART + " > ? AND " + CalendarContract.Events.DTSTART + " < ?",
                new String[]{String.valueOf(calendarId), String.valueOf(now - span), String.valueOf(now + span)}, null)) {
            return c != null ? c.getCount() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Adds an event: {title, start, end?, location?, notes?, calendar?, reminderMinutes?}.
     * {@code start} and {@code end} are local: "2026-11-13" for whole days ({@code end} is
     * then the last day), "2026-11-13T14:30" for a time ({@code end} defaults to an hour
     * later). {@code calendar} picks one by part of its name or account; without it the
     * default one (see {@link #list}). Answers {id, calendar, account, allDay}.
     */
    static JSONObject add(Context ctx, JSONObject ev) throws Exception {
        String title = ev.optString("title", "").trim();
        if (title.isEmpty()) throw new Exception("the event needs a title");
        String start = ev.optString("start", "").trim();
        String end = ev.optString("end", "").trim();
        if (start.isEmpty()) throw new Exception("the event needs a start");
        JSONObject calendar = pick(list(ctx), ev.optString("calendar", "").trim());

        ContentValues v = new ContentValues();
        v.put(CalendarContract.Events.CALENDAR_ID, calendar.getLong("id"));
        v.put(CalendarContract.Events.TITLE, title);
        if (!ev.optString("location", "").trim().isEmpty()) v.put(CalendarContract.Events.EVENT_LOCATION, ev.optString("location").trim());
        if (!ev.optString("notes", "").trim().isEmpty()) v.put(CalendarContract.Events.DESCRIPTION, ev.optString("notes").trim());
        boolean allDay = !start.contains("T");
        try {
            if (allDay) {
                LocalDate first = LocalDate.parse(start);
                LocalDate last = end.isEmpty() ? first : LocalDate.parse(end.contains("T") ? end.substring(0, end.indexOf('T')) : end);
                if (last.isBefore(first)) last = first;
                v.put(CalendarContract.Events.ALL_DAY, 1);
                v.put(CalendarContract.Events.EVENT_TIMEZONE, "UTC");
                v.put(CalendarContract.Events.DTSTART, first.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli());
                v.put(CalendarContract.Events.DTEND, last.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli());
            } else {
                ZoneId zone = ZoneId.systemDefault();
                LocalDateTime from = LocalDateTime.parse(start);
                LocalDateTime to = end.isEmpty() ? from.plusHours(1)
                        : end.contains("T") ? LocalDateTime.parse(end) : LocalDate.parse(end).atTime(from.toLocalTime());
                if (!to.isAfter(from)) to = from.plusHours(1);
                v.put(CalendarContract.Events.EVENT_TIMEZONE, zone.getId());
                v.put(CalendarContract.Events.DTSTART, from.atZone(zone).toInstant().toEpochMilli());
                v.put(CalendarContract.Events.DTEND, to.atZone(zone).toInstant().toEpochMilli());
            }
        } catch (java.time.format.DateTimeParseException e) {
            throw new Exception("start and end must look like 2026-11-13 or 2026-11-13T14:30");
        }
        Uri uri = ctx.getContentResolver().insert(CalendarContract.Events.CONTENT_URI, v);
        if (uri == null) throw new Exception("the calendar refused the event");
        long id = ContentUris.parseId(uri);
        if (ev.has("reminderMinutes") && !ev.isNull("reminderMinutes")) {
            ContentValues r = new ContentValues();
            r.put(CalendarContract.Reminders.EVENT_ID, id);
            r.put(CalendarContract.Reminders.MINUTES, Math.max(0, ev.optInt("reminderMinutes", 0)));
            r.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
            try {
                ctx.getContentResolver().insert(CalendarContract.Reminders.CONTENT_URI, r);
            } catch (Exception ignored) {
                // The event is in; a calendar that takes no reminders is no reason to fail.
            }
        }
        JSONObject out = new JSONObject();
        out.put("id", id);
        out.put("calendar", calendar.optString("name", ""));
        out.put("account", calendar.optString("account", ""));
        out.put("allDay", allDay);
        return out;
    }

    /** The calendar named (part of its name or account), else the default; among several that fit, the best by {@link #better}. */
    static JSONObject pick(JSONArray calendars, String wanted) throws Exception {
        if (calendars.length() == 0) throw new Exception("there is no calendar on this device that events can be added to");
        String w = wanted.toLowerCase(java.util.Locale.ROOT);
        JSONObject best = null;
        for (int i = 0; i < calendars.length(); i++) {
            JSONObject c = calendars.getJSONObject(i);
            boolean named = w.isEmpty()
                    || c.optString("name", "").toLowerCase(java.util.Locale.ROOT).contains(w)
                    || c.optString("account", "").toLowerCase(java.util.Locale.ROOT).contains(w);
            if (named && (best == null || better(c, best))) best = c;
        }
        if (best != null) return best;
        throw new Exception("no calendar here is called \"" + wanted + "\"");
    }
}
