package com.example.ccssync;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the words (with positions) that on-device text recognition found in a
 * screenshot of a CCS trip ("pairing") details page, and turns them into a Trip:
 * pairing code, duty periods with report times, and flights with local times.
 *
 * CCS shows every time in the local time of the airport it belongs to, so each
 * time is attached to that airport's time zone.
 *
 * Plain Java with no Android imports so it can be tested on a desktop JVM.
 */
public final class TripParser {

    // ---------------------------------------------------------------- input

    /** One recognized word and its bounding box in screenshot pixels. */
    public static final class Word {
        public final String text;
        public final int left, top, right, bottom;

        public Word(String text, int left, int top, int right, int bottom) {
            this.text = text;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        double cx() { return (left + right) / 2.0; }
        double cy() { return (top + bottom) / 2.0; }
        int h() { return Math.max(1, bottom - top); }

        @Override public String toString() { return text + "@" + left + "," + top; }
    }

    /** Looks up an airport code's time zone. */
    public interface Airports {
        /** Time zone ID (e.g. "America/Chicago") or null if the code is unknown. */
        String zoneFor(String code);
    }

    // --------------------------------------------------------------- output

    public static final class Leg {
        public String flight;        // "UA 1434"
        public String from, to;      // "SFO", "LAS"
        public ZonedDateTime dep, arr;

        @Override public String toString() {
            return flight + "  " + from + " " + HM.format(dep) + " -> " + to + " " + HM.format(arr)
                + "  (" + dep.toLocalDate() + " " + dep.getZone() + " -> " + arr.toLocalDate() + " " + arr.getZone() + ")";
        }
    }

    public static final class Duty {
        public int number;           // 1-based
        public ZonedDateTime report;
        public final List<Leg> legs = new ArrayList<>();

        /** Release: CCS counts layovers from 15 minutes after the last arrival. */
        public ZonedDateTime end() {
            return legs.isEmpty() ? report : legs.get(legs.size() - 1).arr.plusMinutes(DEBRIEF_MINUTES);
        }
    }

    public static final class Trip {
        public String pairing;       // "F1399"
        public LocalDate startDate;  // first day of the trip
        public final List<Duty> duties = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();

        /** Identifies this trip in the calendar, so a newer screenshot replaces it. */
        public String key() { return pairing + ":" + startDate; }
    }

    static final int DEBRIEF_MINUTES = 15;

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm", Locale.US);

    // -------------------------------------------------------------- parsing

    private static final Pattern TIME = Pattern.compile("^(\\d{1,2})[:.](\\d{2})[A-Za-z]?$");
    private static final Pattern DATE = Pattern.compile("(\\d{1,2})/(\\d{1,2})/(\\d{2,4})");
    private static final Pattern HEADER = Pattern.compile(
        "\\b([A-Z0-9]{4,8})\\s*(?:\\s[O0]\\s*)?[-–—]\\s*(\\d{1,2})/(\\d{1,2})/(\\d{2,4})");
    private static final Pattern FLIGHT_JOINED = Pattern.compile("^UA(\\d{1,4})$");
    private static final Pattern DIGITS = Pattern.compile("^\\d{1,4}$");
    private static final Pattern DAY = Pattern.compile("^\\d{1,2}$");

    private static final class Row {
        final List<Word> words = new ArrayList<>();
        double cy;
        int top = Integer.MAX_VALUE, bottom = Integer.MIN_VALUE;

        void add(Word w) {
            words.add(w);
            cy = (cy * (words.size() - 1) + w.cy()) / words.size();
            top = Math.min(top, w.top);
            bottom = Math.max(bottom, w.bottom);
        }

        String joined() {
            StringBuilder sb = new StringBuilder();
            for (Word w : words) sb.append(w.text).append(' ');
            return sb.toString().trim();
        }
    }

    private static final class RawLeg {
        String flight;
        String depTime, arrTime;
        String fromRaw, toRaw;
        double depX = -1, arrX = -1; // where the times sit, to line up the airport codes
        Integer dayOfMonth;
        Duration block;              // "Flight 03:58" at the right of the segment
        double y;
    }

    private static final class RawDuty {
        double y;
        LocalTime report;
        LocalDate date;
        Duration layoverBefore; // "Layover 15:45" shown just above this duty
        String layoverCity;     // "... in FCA" from that same line
        final List<RawLeg> legs = new ArrayList<>();
    }

    /**
     * @param words      every word the text recognizer found, any order
     * @param imageWidth screenshot width in pixels (column positions are relative to it)
     * @return the trip, or null if this doesn't look like a CCS trip page
     */
    public static Trip parse(List<Word> words, int imageWidth, Airports airports) {
        if (words == null || words.isEmpty()) return null;
        double W = imageWidth;
        List<Row> rows = groupRows(words);

        Trip trip = new Trip();

        // Header "F1399 - 11/06/26": pairing code and start date.
        for (Row r : rows) {
            Matcher m = HEADER.matcher(r.joined().toUpperCase(Locale.US));
            if (m.find()) {
                String code = m.group(1);
                if (code.matches("^[A-Z].*") && !code.startsWith("UA")) {
                    trip.pairing = normalizePairing(code);
                    trip.startDate = toDate(m.group(2), m.group(3), m.group(4));
                    break;
                }
            }
        }

        // Walk rows top to bottom: "Report" rows start duty periods, "UA ####" rows are flights.
        List<RawDuty> duties = new ArrayList<>();
        Duration pendingLayover = null;
        String pendingLayoverCity = null;
        boolean layoverSeen = false;
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            String joinedUpper = r.joined().toUpperCase(Locale.US);

            if (joinedUpper.contains("LAYOVER") || joinedUpper.contains("LAY OVER")) {
                Matcher lm = Pattern.compile("LAY\\s?OVER\\D*(\\d{1,3}):(\\d{2})").matcher(joinedUpper);
                if (lm.find()) {
                    pendingLayover = Duration.ofHours(Integer.parseInt(lm.group(1)))
                        .plusMinutes(Integer.parseInt(lm.group(2)));
                }
                // "15:45inFCA11/04/26": the layover city is read cleanly (no underline).
                Matcher cm = Pattern.compile("\\d:\\d{2}\\s*IN\\s*([A-Z]{3})").matcher(joinedUpper);
                if (cm.find()) pendingLayoverCity = cm.group(1);
                // A layover always ends the duty period, even if the next "DP" header is misread.
                layoverSeen = true;
                continue;
            }

            boolean isDpHeader = joinedUpper.matches(".*\\bDP\\s*[0-9O]{1,2}\\b.*");
            boolean hasReport = joinedUpper.contains("REPORT");
            if (isDpHeader || hasReport) {
                RawDuty d = lastDutyNear(duties, r.cy, r.bottom - r.top);
                if (d == null) {
                    d = new RawDuty();
                    d.y = r.cy;
                    d.layoverBefore = pendingLayover;
                    d.layoverCity = pendingLayoverCity;
                    pendingLayover = null;
                    pendingLayoverCity = null;
                    duties.add(d);
                }
                layoverSeen = false;
                if (hasReport) {
                    for (Word w : r.words) {
                        LocalTime t = time(w.text);
                        if (t != null && w.cx() > W * 0.5) d.report = t;
                    }
                }
                if (isDpHeader && d.date == null) {
                    Matcher m = DATE.matcher(r.joined());
                    if (m.find()) d.date = toDate(m.group(1), m.group(2), m.group(3));
                }
                continue;
            }

            List<Word> times = new ArrayList<>();
            for (Word w : r.words) {
                if (time(w.text) != null && w.cx() > W * 0.25 && w.cx() < W * 0.63) times.add(w);
            }
            times.sort(Comparator.comparingDouble(Word::cx));
            String flight = flightNumber(r.words);
            // Segments: a UA flight, or any row under a duty header with a departure
            // and arrival time (deadheads, ground transport like "H FAKE").
            if (flight == null) {
                if (duties.isEmpty() || times.size() < 2) continue;
                flight = segmentLabel(r.words, W);
                if (flight == null) continue;
            }

            RawLeg leg = new RawLeg();
            leg.flight = flight;
            leg.y = r.cy;
            if (times.size() >= 2) {
                leg.depTime = times.get(0).text;
                leg.arrTime = times.get(1).text;
                leg.depX = times.get(0).cx();
                leg.arrX = times.get(1).cx();
            }

            // Airport codes sit on the line under the times.
            List<Word> codes = new ArrayList<>();
            for (int j = i + 1; j < rows.size() && j <= i + 2; j++) {
                Row below = rows.get(j);
                if (flightNumber(below.words) != null || countMidTimes(below.words, W) >= 2) break;
                for (Word w : below.words) {
                    if (w.cx() > W * 0.28 && w.cx() < W * 0.66 && airportish(w.text) != null) codes.add(w);
                }
                if (codes.size() >= 2) break;
            }
            codes.sort(Comparator.comparingDouble(Word::cx));
            if (leg.depX >= 0) {
                // Each code sits under its time; match by position so one unreadable
                // code doesn't throw off the other.
                for (Word w : codes) {
                    boolean nearDep = Math.abs(w.cx() - leg.depX) <= Math.abs(w.cx() - leg.arrX);
                    double dist = Math.abs(w.cx() - (nearDep ? leg.depX : leg.arrX));
                    if (dist > W * 0.12) continue;
                    if (nearDep && leg.fromRaw == null) leg.fromRaw = airportish(w.text);
                    else if (!nearDep && leg.toRaw == null) leg.toRaw = airportish(w.text);
                }
            } else if (codes.size() >= 2) {
                leg.fromRaw = airportish(codes.get(0).text);
                leg.toRaw = airportish(codes.get(1).text);
            }

            // Flight time, on the line under "Flight" at the right.
            for (int j = i + 1; j < rows.size() && j <= i + 2 && leg.block == null; j++) {
                Row below = rows.get(j);
                if (flightNumber(below.words) != null || countMidTimes(below.words, W) >= 2) break;
                for (Word w : below.words) {
                    LocalTime t = w.cx() > W * 0.68 && w.cx() < W * 0.79 ? time(w.text) : null;
                    if (t != null) leg.block = Duration.ofMinutes(t.toSecondOfDay() / 60);
                }
            }

            // Day-of-month badge at the far left ("06").
            double h = r.bottom - r.top;
            Word best = null;
            for (Word w : words) {
                if (w.cx() < W * 0.12 && DAY.matcher(clean(w.text)).matches()
                    && w.cy() > r.cy - 1.5 * h && w.cy() < r.cy + 3 * h) {
                    if (best == null || Math.abs(w.cy() - r.cy) < Math.abs(best.cy() - r.cy)) best = w;
                }
            }
            if (best != null) {
                int day = Integer.parseInt(clean(best.text));
                if (day >= 1 && day <= 31) leg.dayOfMonth = day;
            }

            if (duties.isEmpty() || (layoverSeen && !duties.get(duties.size() - 1).legs.isEmpty())) {
                RawDuty d = new RawDuty();
                d.y = r.cy;
                d.layoverBefore = pendingLayover;
                d.layoverCity = pendingLayoverCity;
                pendingLayover = null;
                pendingLayoverCity = null;
                duties.add(d);
            }
            layoverSeen = false;
            duties.get(duties.size() - 1).legs.add(leg);
        }

        duties.removeIf(d -> d.legs.isEmpty());
        if (duties.isEmpty()) return null;

        if (trip.startDate == null) trip.startDate = duties.get(0).date;
        if (trip.startDate == null) return null;
        if (trip.pairing == null) {
            trip.pairing = "TRIP";
            trip.warnings.add("Couldn't read the trip code");
        }

        // Airport codes. CCS underlines them, so text recognition often misreads
        // them (DEN as "REN", FCA as "ESA", SFO as "SEQ") or misses one. Work from
        // what's certain outward:
        //   1. codes read exactly as a United station
        //   2. layover cities ("Layover 15:45 in FCA"), which are read cleanly
        //   3. flights connect: each departure is the previous arrival
        //   4. fuzzy-match what's left, then connect again
        //   5. trips start and end at the same base
        List<RawLeg> allLegs = new ArrayList<>();
        List<Integer> dutyFirstLeg = new ArrayList<>();
        for (RawDuty d : duties) {
            dutyFirstLeg.add(allLegs.size());
            allLegs.addAll(d.legs);
        }
        int nLegs = allLegs.size();
        String[] from = new String[nLegs];
        String[] to = new String[nLegs];
        for (int k = 0; k < nLegs; k++) {
            RawLeg l = allLegs.get(k);
            if (l.fromRaw != null && PREFERRED.contains(l.fromRaw)) from[k] = l.fromRaw;
            if (l.toRaw != null && PREFERRED.contains(l.toRaw)) to[k] = l.toRaw;
        }
        for (int di = 1; di < duties.size(); di++) {
            String city = duties.get(di).layoverCity;
            if (city == null) continue;
            String c = PREFERRED.contains(city) ? city : resolveAirport(city, airports);
            if (c == null) continue;
            int firstLeg = dutyFirstLeg.get(di);
            if (from[firstLeg] == null) from[firstLeg] = c;
            if (firstLeg > 0 && to[firstLeg - 1] == null) to[firstLeg - 1] = c;
        }
        // The trip code's first letter is the base the trip starts and ends at
        // (F1399 = SFO, D... = DEN), including out-of-base pickups. It's read
        // cleanly, unlike the underlined airport codes, so it settles both ends.
        String base = baseFor(trip.pairing);
        if (base != null && nLegs > 0) {
            boolean readsAgree = from[0] != null && from[0].equals(to[nLegs - 1]);
            if (readsAgree && !from[0].equals(base)) {
                // Both ends read exactly as another airport: trust the screen over the code.
                trip.warnings.add("Trip code " + trip.pairing + " suggests " + base + " but the trip starts and ends at " + from[0]);
            } else {
                if (from[0] == null) from[0] = base;
                if (to[nLegs - 1] == null) to[nLegs - 1] = base;
                if (!from[0].equals(base) && !readsAgree) from[0] = base;
                if (!to[nLegs - 1].equals(base) && !readsAgree) to[nLegs - 1] = base;
            }
        }
        connect(from, to);
        // Fuzzy matches: where a misread code could be several airports ("ANS":
        // AMS or ANC), pick the one the connecting flight's code also allows.
        List<List<String>> fromC = new ArrayList<>(), toC = new ArrayList<>();
        for (int k = 0; k < nLegs; k++) {
            fromC.add(airportCandidates(allLegs.get(k).fromRaw));
            toC.add(airportCandidates(allLegs.get(k).toRaw));
        }
        for (int k = 0; k < nLegs; k++) {
            if (to[k] == null) {
                List<String> other = k + 1 < nLegs ? (from[k + 1] != null ? List.of(from[k + 1]) : fromC.get(k + 1)) : null;
                to[k] = pickAirport(toC.get(k), other, allLegs.get(k).toRaw, airports);
            }
            if (from[k] == null) {
                List<String> other = k > 0 ? (to[k - 1] != null ? List.of(to[k - 1]) : toC.get(k - 1)) : null;
                from[k] = pickAirport(fromC.get(k), other, allLegs.get(k).fromRaw, airports);
            }
        }
        connect(from, to);
        if (nLegs > 1) {
            if (from[0] == null) from[0] = to[nLegs - 1];
            if (to[nLegs - 1] == null) to[nLegs - 1] = from[0];
            if (from[0] != null && to[nLegs - 1] != null && !from[0].equals(to[nLegs - 1])) {
                boolean firstOk = PREFERRED.contains(from[0]), lastOk = PREFERRED.contains(to[nLegs - 1]);
                if (lastOk && !firstOk) from[0] = to[nLegs - 1];
                else if (firstOk && !lastOk) to[nLegs - 1] = from[0];
            }
        }

        // Turn local clock times into real moments.
        ZonedDateTime prevEnd = null;
        ZoneId prevZone = null; // where the previous flight landed
        int legIndex = 0;
        for (int di = 0; di < duties.size(); di++) {
            RawDuty rd = duties.get(di);
            Duty duty = new Duty();
            duty.number = di + 1;

            RawLeg first = rd.legs.get(0);
            String firstFrom = from[legIndex];
            ZoneId firstZone = firstFrom == null && prevZone != null ? prevZone : zone(firstFrom, airports, trip);
            LocalTime firstDep = time(first.depTime);

            LocalDate date = rd.date;
            if (date == null && first.dayOfMonth != null) {
                LocalDate b = dayOnOrAfter(trip.startDate, first.dayOfMonth);
                LocalDate min = prevEnd == null ? trip.startDate : prevEnd.toLocalDate();
                if (b != null && !b.isBefore(min) && !b.isAfter(min.plusDays(3))) date = b;
            }
            if (date == null && di == 0) date = trip.startDate;

            LocalTime reportTime = rd.report;
            if (reportTime == null && rd.layoverBefore != null && prevEnd != null) {
                // Report = previous release + the layover CCS shows (exact, even when
                // the report time itself is covered on screen).
                reportTime = prevEnd.plus(rd.layoverBefore).withZoneSameInstant(firstZone).toLocalTime();
            }
            if (reportTime == null && firstDep != null) {
                reportTime = firstDep.minusMinutes(60);
                trip.warnings.add("Duty " + duty.number + ": no report time found, using 1 hour before departure");
            }
            if (reportTime == null) return null;

            if (date == null) {
                // Not on screen: first day after the previous duty that leaves real rest (8h+).
                LocalDate cand = prevEnd.withZoneSameInstant(firstZone).toLocalDate();
                while (ZonedDateTime.of(cand, reportTime, firstZone).isBefore(prevEnd.plusHours(8))) {
                    cand = cand.plusDays(1);
                }
                date = cand;
            }
            duty.report = ZonedDateTime.of(date, reportTime, firstZone);

            ZonedDateTime prevArr = null;
            for (RawLeg rl : rd.legs) {
                Leg leg = new Leg();
                leg.flight = rl.flight;
                leg.from = from[legIndex];
                leg.to = to[legIndex];
                legIndex++;

                LocalTime dep = time(rl.depTime);
                LocalTime arr = time(rl.arrTime);
                if (dep == null || arr == null) {
                    trip.warnings.add("Skipped " + rl.flight + ": couldn't read its times");
                    prevZone = leg.to == null ? null : zone(leg.to, airports, trip);
                    continue;
                }
                // An unreadable airport must not drop the flight (that can lose a whole
                // day): keep it as "???" and work out its time zone from the flight time.
                if (leg.from == null || leg.to == null) {
                    trip.warnings.add("Couldn't read an airport on " + rl.flight + " (shown as ???)");
                }
                ZoneId zFrom = leg.from != null ? zone(leg.from, airports, trip)
                    : prevZone != null ? prevZone : null;
                ZoneId zTo = leg.to != null ? zone(leg.to, airports, trip) : null;
                if (zFrom == null) {
                    ZoneId z = zTo == null ? null : zoneFromBlock(duty.report.toLocalDate(), arr, zTo, dep, rl.block, -1);
                    zFrom = z != null ? z : zTo != null ? zTo : firstZone;
                }
                if (zTo == null) {
                    ZoneId z = zoneFromBlock(duty.report.toLocalDate(), dep, zFrom, arr, rl.block, 1);
                    zTo = z != null ? z : zFrom;
                }
                if (leg.from == null) leg.from = UNREAD;
                if (leg.to == null) leg.to = UNREAD;
                prevZone = zTo;

                // The flight leaves after the report (or the previous arrival).
                // The small date bubble beside it is often misread ("24" as "22",
                // "13" as "3"), so it's only trusted when it agrees with that.
                ZonedDateTime floor = prevArr != null ? prevArr : duty.report.minusHours(1);
                LocalDate expected = floor.withZoneSameInstant(zFrom).toLocalDate();
                LocalDate badge = rl.dayOfMonth != null ? dayOnOrAfter(trip.startDate, rl.dayOfMonth) : null;
                ZonedDateTime depZ;
                if (badge != null && !badge.isBefore(expected) && !badge.isAfter(expected.plusDays(1))) {
                    depZ = ZonedDateTime.of(badge, dep, zFrom);
                    if (depZ.isBefore(floor)) depZ = depZ.plusDays(1);
                } else {
                    depZ = ZonedDateTime.of(expected, dep, zFrom);
                    while (depZ.isBefore(floor)) depZ = depZ.plusDays(1);
                }

                ZonedDateTime arrZ = ZonedDateTime.of(depZ.withZoneSameInstant(zTo).toLocalDate(), arr, zTo);
                while (arrZ.isBefore(depZ)) arrZ = arrZ.plusDays(1);

                leg.dep = depZ;
                leg.arr = arrZ;
                duty.legs.add(leg);
                prevArr = arrZ;
            }
            if (!duty.legs.isEmpty()) {
                // A report shown after the first departure means it was the evening before.
                if (duty.report.isAfter(duty.legs.get(0).dep)) duty.report = duty.report.minusDays(1);
                trip.duties.add(duty);
                prevEnd = duty.end();
            }
        }
        return trip.duties.isEmpty() ? null : trip;
    }

    // ----------------------------------------------------------- helpers

    /** Shown in place of an airport code that couldn't be read. */
    static final String UNREAD = "???";

    /**
     * The UTC offset of an unreadable airport, from the clock time at the known
     * end, the flight time, and the clock time at the unknown end.
     * @param direction 1 if the unknown end is the arrival, -1 if the departure
     */
    private static ZoneId zoneFromBlock(LocalDate date, LocalTime known, ZoneId knownZone, LocalTime unknown,
                                        Duration block, int direction) {
        if (block == null || block.isZero()) return null;
        ZonedDateTime other = ZonedDateTime.of(date, known, knownZone).plus(block.multipliedBy(direction))
            .withZoneSameInstant(java.time.ZoneOffset.UTC);
        int min = unknown.toSecondOfDay() / 60 - other.toLocalTime().toSecondOfDay() / 60;
        if (min % 30 != 0) return null; // a time was misread
        while (min < -11 * 60) min += 24 * 60;
        while (min > 13 * 60) min -= 24 * 60;
        int abs = Math.abs(min);
        return ZoneId.of(String.format(Locale.US, "GMT%s%02d:%02d", min < 0 ? "-" : "+", abs / 60, abs % 60));
    }

    private static List<Row> groupRows(List<Word> words) {
        List<Word> sorted = new ArrayList<>(words);
        sorted.sort(Comparator.comparingDouble(Word::cy));
        List<Integer> heights = new ArrayList<>();
        for (Word w : sorted) heights.add(w.h());
        Collections.sort(heights);
        double medianH = heights.get(heights.size() / 2);

        List<Row> rows = new ArrayList<>();
        Row cur = null;
        for (Word w : sorted) {
            if (cur == null || Math.abs(w.cy() - cur.cy) > medianH * 0.55) {
                cur = new Row();
                rows.add(cur);
            }
            cur.add(w);
        }
        for (Row r : rows) r.words.sort(Comparator.comparingDouble(Word::cx));
        return rows;
    }

    private static RawDuty lastDutyNear(List<RawDuty> duties, double y, double rowH) {
        if (duties.isEmpty()) return null;
        RawDuty d = duties.get(duties.size() - 1);
        // "DP 01 ... Report 15:50" can split into two rows; treat them as one header.
        return d.legs.isEmpty() && Math.abs(d.y - y) < Math.max(rowH, 10) * 2.5 ? d : null;
    }

    private static int countMidTimes(List<Word> rowWords, double W) {
        int n = 0;
        for (Word w : rowWords) if (time(w.text) != null && w.cx() > W * 0.25 && w.cx() < W * 0.63) n++;
        return n;
    }

    /** Left-column label of a non-UA segment, e.g. "H FAKE" (day badge excluded). */
    private static String segmentLabel(List<Word> rowWords, double W) {
        StringBuilder sb = new StringBuilder();
        for (Word w : rowWords) {
            if (w.cx() < W * 0.12 || w.cx() > W * 0.32) continue;
            String t = clean(w.text);
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(t);
        }
        return sb.length() == 0 ? "Segment" : sb.toString();
    }

    private static String flightNumber(List<Word> rowWords) {
        for (int i = 0; i < rowWords.size(); i++) {
            String t = clean(rowWords.get(i).text).toUpperCase(Locale.US);
            Matcher m = FLIGHT_JOINED.matcher(t);
            if (m.matches()) return "UA " + m.group(1);
            if (t.equals("UA") && i + 1 < rowWords.size()) {
                String n = clean(rowWords.get(i + 1).text);
                if (DIGITS.matcher(n).matches()) return "UA " + n;
            }
        }
        return null;
    }

    static LocalTime time(String s) {
        if (s == null) return null;
        Matcher m = TIME.matcher(clean(s));
        if (!m.matches()) return null;
        int h = Integer.parseInt(m.group(1)), min = Integer.parseInt(m.group(2));
        if (h > 23 || min > 59) return null;
        return LocalTime.of(h, min);
    }

    private static String clean(String s) {
        return s.trim().replaceAll("^[^A-Za-z0-9]+|[^A-Za-z0-9]+$", "");
    }

    /** A token that could be a 3-letter airport code (allowing for common misreads). */
    static String airportish(String s) {
        String t = clean(s).toUpperCase(Locale.US);
        if (t.length() != 3) return null;
        if (t.equals("HOL") || t.equals("UA")) return null;
        StringBuilder sb = new StringBuilder();
        for (char c : t.toCharArray()) {
            switch (c) {
                case '0': sb.append('O'); break;
                case '5': sb.append('S'); break;
                case '1': sb.append('I'); break;
                case '8': sb.append('B'); break;
                case '6': sb.append('G'); break;
                case '2': sb.append('Z'); break;
                default:
                    if (c < 'A' || c > 'Z') return null;
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    /** United stations a misread code could be, closest first (up to two look-alike letters). */
    static List<String> airportCandidates(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        if (PREFERRED.contains(raw)) { out.add(raw); return out; }
        for (int i = 0; i < 3; i++) {
            for (String[] c : CONFUSIONS) {
                if (raw.charAt(i) != c[0].charAt(0)) continue;
                String v = raw.substring(0, i) + c[1] + raw.substring(i + 1);
                if (PREFERRED.contains(v) && !out.contains(v)) out.add(v);
            }
        }
        for (int i = 0; i < 3; i++) {
            for (String[] c1 : CONFUSIONS) {
                if (raw.charAt(i) != c1[0].charAt(0)) continue;
                String v1 = raw.substring(0, i) + c1[1] + raw.substring(i + 1);
                for (int j = i + 1; j < 3; j++) {
                    for (String[] c2 : CONFUSIONS) {
                        if (v1.charAt(j) != c2[0].charAt(0)) continue;
                        String v2 = v1.substring(0, j) + c2[1] + v1.substring(j + 1);
                        if (PREFERRED.contains(v2) && !out.contains(v2)) out.add(v2);
                    }
                }
            }
        }
        return out;
    }

    private static String pickAirport(List<String> cands, List<String> neighbour, String raw, Airports airports) {
        if (neighbour != null) {
            for (String c : cands) if (neighbour.contains(c)) return c;
        }
        if (!cands.isEmpty()) return cands.get(0);
        return raw != null && airports.zoneFor(raw) != null ? raw : null;
    }

    /** Fills gaps so each departure matches the previous arrival. */
    private static void connect(String[] from, String[] to) {
        for (int pass = 0; pass < 2; pass++) {
            for (int k = 0; k + 1 < from.length; k++) {
                if (to[k] == null && from[k + 1] != null) to[k] = from[k + 1];
                else if (from[k + 1] == null && to[k] != null) from[k + 1] = to[k];
            }
        }
    }

    // Letters text recognition commonly mixes up.
    private static final String[][] CONFUSIONS = {
        {"E", "F"}, {"F", "E"}, {"Q", "O"}, {"O", "Q"}, {"O", "D"}, {"D", "O"},
        {"C", "G"}, {"G", "C"}, {"I", "L"}, {"L", "I"}, {"I", "T"}, {"T", "I"},
        {"U", "V"}, {"V", "U"}, {"M", "N"}, {"N", "M"}, {"B", "R"}, {"R", "B"},
        {"P", "R"}, {"H", "N"}, {"K", "X"}, {"W", "V"},
        // Seen on dotted-underlined CCS codes: DEN->"REN", FCA->"ESA", SFO->"SEQ".
        {"R", "D"}, {"D", "R"}, {"S", "C"}, {"C", "S"}, {"E", "C"}, {"A", "N"}, {"N", "A"},
        {"S", "F"}, {"Q", "D"}, {"E", "B"}, {"B", "E"}, {"J", "I"}, {"Y", "V"},
    };

    static String resolveAirport(String raw, Airports airports) {
        if (raw == null) return null;
        if (PREFERRED.contains(raw)) return raw;
        for (int i = 0; i < 3; i++) {
            for (String[] c : CONFUSIONS) {
                if (raw.charAt(i) == c[0].charAt(0)) {
                    String v = raw.substring(0, i) + c[1] + raw.substring(i + 1);
                    if (PREFERRED.contains(v)) return v;
                }
            }
        }
        // Two misread letters (e.g. "SEQ" for SFO: E/F and Q/O).
        for (int i = 0; i < 3; i++) {
            for (String[] c1 : CONFUSIONS) {
                if (raw.charAt(i) != c1[0].charAt(0)) continue;
                String v1 = raw.substring(0, i) + c1[1] + raw.substring(i + 1);
                for (int j = i + 1; j < 3; j++) {
                    for (String[] c2 : CONFUSIONS) {
                        if (v1.charAt(j) != c2[0].charAt(0)) continue;
                        String v2 = v1.substring(0, j) + c2[1] + v1.substring(j + 1);
                        if (PREFERRED.contains(v2)) return v2;
                    }
                }
            }
        }
        if (airports.zoneFor(raw) != null) return raw;
        return null;
    }

    /** Two trip codes that differ only by look-alike characters (0/O, 9/O, 1/I, 8/B, 5/S). */
    static boolean sameCode(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        a = a.toUpperCase(Locale.US);
        b = b.toUpperCase(Locale.US);
        int diffs = 0;
        for (int i = 0; i < a.length(); i++) {
            char x = a.charAt(i), y = b.charAt(i);
            if (x == y) continue;
            if (!lookAlike(x, y)) return false;
            diffs++;
        }
        return diffs <= 2;
    }

    private static boolean lookAlike(char x, char y) {
        String[] groups = {"0OQD9", "1IL", "8B", "5S", "2Z", "6G"};
        for (String g : groups) if (g.indexOf(x) >= 0 && g.indexOf(y) >= 0) return true;
        return false;
    }

    /** Trip codes are a letter then digits/letters; "DO896" is D0896 misread. */
    static String normalizePairing(String code) {
        if (code == null || code.length() < 2) return code;
        String c = code.toUpperCase(Locale.US);
        String rest = c.substring(1);
        if (rest.matches("[0-9O]+") && rest.matches(".*\\d.*")) rest = rest.replace('O', '0');
        return c.charAt(0) + rest;
    }

    // ------------------------------------------------- month view

    /** The CCS month calendar: which trip codes it shows for which month. */
    public static final class MonthView {
        public java.time.YearMonth month;
        public final Set<String> codes = new HashSet<>();
        /** The day each code is shown on (the trip's first day, or a week's first day). */
        public final java.util.Map<String, Set<LocalDate>> codeDays = new java.util.HashMap<>();
        /** Every day that has a trip code written in it. */
        public final Set<LocalDate> daysWithCode = new HashSet<>();
        /** First and last day the screenshot's grid shows (it includes a few days of the months around it). */
        public LocalDate firstDay, lastDay;

        /**
         * True if a trip starting on this day must appear in this screenshot. CCS
         * doesn't write trip codes in the greyed-out days of the months around it,
         * so those days say nothing: only the month itself counts.
         */
        public boolean covers(LocalDate day) {
            return java.time.YearMonth.from(day).equals(month)
                && (firstDay == null || !day.isBefore(firstDay))
                && (lastDay == null || !day.isAfter(lastDay));
        }

        /** True if CCS shows this trip code (allowing O/0 and 9/O-style misreads). */
        public boolean shows(String code) {
            if (code == null) return false;
            for (String c : codes) if (sameCode(c, code)) return true;
            return false;
        }
    }

    private static final Pattern MONTH_HEADER = Pattern.compile(
        "\\b(JANUARY|FEBRUARY|MARCH|APRIL|MAY|JUNE|JULY|AUGUST|SEPTEMBER|OCTOBER|NOVEMBER|DECEMBER)\\s*(20\\d\\d)\\b");
    private static final Pattern TRIP_CODE = Pattern.compile("^[A-Z][0-9A-Z]{3,6}$");

    /**
     * Reads a screenshot of the CCS month calendar ("December 2026" with trip
     * codes like F5013 in the day cells). Returns null if it isn't one.
     */
    public static MonthView parseMonth(List<Word> words) {
        if (words == null || words.isEmpty()) return null;
        StringBuilder all = new StringBuilder();
        for (Word w : words) all.append(w.text).append(' ');
        String up = all.toString().toUpperCase(Locale.US);
        // A trip details page also has dates; month pages have none of these.
        if (up.contains("REPORT") || up.contains("CHECK-IN") || up.contains("LAYOVER")) return null;
        Matcher m = MONTH_HEADER.matcher(up);
        if (!m.find()) return null;
        MonthView v = new MonthView();
        v.month = java.time.YearMonth.of(Integer.parseInt(m.group(2)),
            java.time.Month.valueOf(m.group(1)));
        // Day numbers of the grid, to place each code on its date.
        List<Word> dayNums = new ArrayList<>();
        Word header = null;
        for (Word w : words) {
            String t = clean(w.text);
            if (t.matches("\\d{1,2}") && Integer.parseInt(t) >= 1 && Integer.parseInt(t) <= 31) dayNums.add(w);
            if (header == null && t.toUpperCase(Locale.US).matches("20\\d\\d")) header = w;
        }
        final double headerBottom = header == null ? 0 : header.bottom;
        dayNums.removeIf(w -> w.top < headerBottom);
        // Grid rows top to bottom; the first row may start in the previous month,
        // the last rows may run into the next.
        List<Double> rowYs = new ArrayList<>();
        dayNums.sort(Comparator.comparingDouble(Word::cy));
        for (Word w : dayNums) {
            if (rowYs.isEmpty() || w.cy() - rowYs.get(rowYs.size() - 1) > w.h() * 1.5) rowYs.add(w.cy());
        }

        java.util.Map<Word, LocalDate> grid = gridDates(dayNums, rowYs, v.month);
        for (LocalDate d : grid.values()) {
            if (v.firstDay == null || d.isBefore(v.firstDay)) v.firstDay = d;
            if (v.lastDay == null || d.isAfter(v.lastDay)) v.lastDay = d;
        }
        for (Word w : words) {
            String t = clean(w.text).toUpperCase(Locale.US);
            if (!TRIP_CODE.matcher(t).matches() || !t.matches(".*\\d.*")) continue;
            if (BASES.get(t.charAt(0)) == null) continue;
            String code = normalizePairing(t);
            v.codes.add(code);
            LocalDate day = cellDate(w, dayNums, rowYs, v.month);
            if (day != null) {
                v.codeDays.computeIfAbsent(code, k -> new HashSet<>()).add(day);
                v.daysWithCode.add(day);
            }
        }
        return v.codes.isEmpty() ? null : v;
    }

    /** The date of the grid cell a code sits in: the nearest day number above it in its column. */
    private static LocalDate cellDate(Word code, List<Word> dayNums, List<Double> rowYs, java.time.YearMonth month) {
        Word best = null;
        for (Word d : dayNums) {
            if (d.cy() >= code.top) continue;
            // Same column: the code starts just right of the cell's left edge, so
            // compare with the day number's column (centered in the cell).
            double colW = 1e9;
            for (Word o : dayNums) {
                if (o != d && Math.abs(o.cy() - d.cy()) < d.h()) colW = Math.min(colW, Math.abs(o.cx() - d.cx()));
            }
            if (colW == 1e9) colW = 160;
            if (code.left < d.cx() - colW * 0.6 || code.left > d.cx() + colW * 0.5) continue;
            if (best == null || d.cy() > best.cy()) best = d;
        }
        if (best == null) return null;
        return gridDates(dayNums, rowYs, month).get(best);
    }

    /**
     * Dates for the grid's day numbers, read in order: days before the first "1"
     * are the previous month, days after the next "1" the following month.
     */
    private static java.util.Map<Word, LocalDate> gridDates(List<Word> dayNums, List<Double> rowYs, java.time.YearMonth month) {
        List<Word> order = new ArrayList<>(dayNums);
        order.sort((x, y) -> {
            int rx = rowOf(x, rowYs), ry = rowOf(y, rowYs);
            return rx != ry ? Integer.compare(rx, ry) : Double.compare(x.cx(), y.cx());
        });
        boolean anyOne = false;
        for (Word w : order) if (clean(w.text).equals("1")) anyOne = true;
        java.util.Map<Word, LocalDate> out = new java.util.HashMap<>();
        int phase = anyOne ? -1 : 0;
        int last = 0;
        for (Word w : order) {
            int day = Integer.parseInt(clean(w.text));
            if (day < last && day <= 7 && last >= 28) phase++; // wrapped into a new month
            else if (phase == -1 && day == 1) phase = 0;
            last = day;
            java.time.YearMonth ym = month.plusMonths(Math.max(-1, Math.min(1, phase)));
            try {
                out.put(w, ym.atDay(day));
            } catch (Exception e) {
                // not a real date (misread number)
            }
        }
        return out;
    }

    private static int rowOf(Word w, List<Double> rowYs) {
        int row = 0;
        for (int i = 0; i < rowYs.size(); i++) if (Math.abs(rowYs.get(i) - w.cy()) < w.h() * 1.5) row = i;
        return row;
    }

    /** United flight attendant bases by the trip code's first letter. */
    static final java.util.Map<Character, String> BASES = new java.util.HashMap<>();
    static {
        BASES.put('F', "SFO");
        BASES.put('D', "DEN");
        BASES.put('I', "ORD");
        BASES.put('E', "EWR");
        BASES.put('W', "IAD");
        BASES.put('H', "IAH");
        BASES.put('L', "LAX");
    }

    /** The base a trip starts and ends at, from its code (null if unknown). */
    static String baseFor(String pairing) {
        if (pairing == null || pairing.isEmpty() || pairing.equals("TRIP")) return null;
        return BASES.get(Character.toUpperCase(pairing.charAt(0)));
    }

    private static ZoneId zone(String code, Airports airports, Trip trip) {
        String z = code == null ? null : airports.zoneFor(code);
        if (z == null) {
            String msg = "Unknown airport " + code + ": used the phone's time zone";
            if (!trip.warnings.contains(msg)) trip.warnings.add(msg);
            return ZoneId.systemDefault();
        }
        return ZoneId.of(z);
    }

    private static LocalDate toDate(String mm, String dd, String yy) {
        int y = Integer.parseInt(yy);
        if (y < 100) y += 2000;
        try {
            return LocalDate.of(y, Integer.parseInt(mm), Integer.parseInt(dd));
        } catch (Exception e) {
            return null;
        }
    }

    /** The first date on or after `start` with the given day of month (trips cross month ends). */
    private static LocalDate dayOnOrAfter(LocalDate start, int day) {
        LocalDate d = start;
        for (int i = 0; i < 45; i++, d = d.plusDays(1)) {
            if (d.getDayOfMonth() == day) return d;
        }
        return null;
    }

    // ------------------------------------------------- calendar formatting

    /** One calendar event per duty day. */
    public static final class EventSpec {
        public String title, description, location;
        public ZonedDateTime start, end;
    }

    /** The trip as a whole, shown as an all-day bar across the days it covers. */
    public static final class TripSpan {
        public String title, description;
        public LocalDate firstDay, lastDay; // inclusive
    }

    public static TripSpan toSpan(Trip trip) {
        TripSpan t = new TripSpan();
        Duty first = trip.duties.get(0);
        Duty last = trip.duties.get(trip.duties.size() - 1);
        t.firstDay = first.report.toLocalDate();
        t.lastDay = last.end().toLocalDate();
        if (t.lastDay.isBefore(t.firstDay)) t.lastDay = t.firstDay;
        long days = java.time.temporal.ChronoUnit.DAYS.between(t.firstDay, t.lastDay) + 1;

        StringBuilder route = new StringBuilder(first.legs.get(0).from);
        for (int i = 0; i + 1 < trip.duties.size(); i++) {
            Duty d = trip.duties.get(i);
            route.append('-').append(d.legs.get(d.legs.size() - 1).to);
        }
        route.append('-').append(last.legs.get(last.legs.size() - 1).to);
        t.title = "\u2708 " + trip.pairing + " \u00b7 " + (days == 1 ? "Rpt " + HM.format(first.report) : days + "-day trip")
            + " \u00b7 " + route;

        StringBuilder sb = new StringBuilder();
        sb.append("Report ").append(HM.format(first.report)).append(' ').append(first.legs.get(0).from)
          .append(" on ").append(first.report.toLocalDate()).append('\n');
        sb.append("Release ").append(HM.format(last.end())).append(' ').append(last.legs.get(last.legs.size() - 1).to)
          .append(" on ").append(last.end().toLocalDate()).append('\n');
        for (int i = 0; i + 1 < trip.duties.size(); i++) {
            Duty d = trip.duties.get(i);
            Duration rest = Duration.between(d.end(), trip.duties.get(i + 1).report);
            sb.append("Layover ").append(d.legs.get(d.legs.size() - 1).to).append(' ')
              .append(rest.toHours()).append('h').append(String.format(Locale.US, "%02d", rest.toMinutesPart())).append('\n');
        }
        sb.append("Each duty day is a separate timed event.\n");
        t.description = sb.toString();
        return t;
    }

    public static List<EventSpec> toEvents(Trip trip) {
        List<EventSpec> out = new ArrayList<>();
        for (int i = 0; i < trip.duties.size(); i++) {
            Duty d = trip.duties.get(i);
            EventSpec e = new EventSpec();
            StringBuilder route = new StringBuilder(d.legs.get(0).from);
            for (Leg l : d.legs) route.append('-').append(l.to);
            // Google Calendar shows events in the phone's time zone, so put the local
            // report time (as CCS shows it) in the title.
            e.title = "✈ " + trip.pairing + " · Rpt " + HM.format(d.report) + " · " + route;
            e.location = d.legs.get(0).from;
            e.start = d.report;
            e.end = d.end();

            StringBuilder sb = new StringBuilder();
            sb.append("Duty ").append(d.number).append(" of ").append(trip.duties.size())
              .append(" · Report ").append(HM.format(d.report)).append(' ').append(d.legs.get(0).from).append('\n');
            for (Leg l : d.legs) {
                sb.append(l.flight).append("  ").append(l.from).append(' ').append(HM.format(l.dep))
                  .append(" → ").append(l.to).append(' ').append(HM.format(l.arr)).append('\n');
            }
            sb.append("Release ").append(HM.format(d.end())).append(' ')
              .append(d.legs.get(d.legs.size() - 1).to).append(" (15 min after arrival)\n");
            if (i + 1 < trip.duties.size()) {
                Leg last = d.legs.get(d.legs.size() - 1);
                Duration rest = Duration.between(d.end(), trip.duties.get(i + 1).report);
                sb.append("Layover ").append(last.to).append(" · ")
                  .append(rest.toHours()).append('h').append(String.format(Locale.US, "%02d", rest.toMinutesPart()))
                  .append(" layover\n");
            }
            sb.append("(Times are local to each airport.)\n");
            out.add(e);
            e.description = sb.toString();
        }
        return out;
    }

    // United domestic network and common international stations. Used to correct
    // misread codes (e.g. "SEO" -> "SFO") toward airports United actually flies.
    static final Set<String> PREFERRED = new HashSet<>(Arrays.asList(
        "SFO", "DEN", "ORD", "IAH", "EWR", "IAD", "LAX", "GUM", "LAS", "SEA", "PDX", "SAN", "SJC",
        "OAK", "SMF", "SNA", "ONT", "BUR", "PSP", "SBA", "FAT", "RNO", "PHX", "TUS", "ABQ", "ELP",
        "SLC", "BOI", "ANC", "FAI", "HNL", "OGG", "KOA", "LIH", "ITO", "MSP", "DTW", "STL", "MCI",
        "OMA", "DSM", "MKE", "MDW", "IND", "CMH", "CLE", "CVG", "DAY", "PIT", "BUF", "ROC", "SYR",
        "ALB", "BDL", "PVD", "BOS", "MHT", "PWM", "BTV", "LGA", "JFK", "HPN", "ISP", "PHL", "BWI",
        "DCA", "RIC", "ORF", "RDU", "CLT", "GSO", "GSP", "CHS", "SAV", "JAX", "MCO", "TPA", "RSW",
        "FLL", "MIA", "PBI", "SRQ", "PNS", "ATL", "BNA", "MEM", "SDF", "BHM", "MSY", "AUS", "SAT",
        "DFW", "DAL", "HOU", "OKC", "TUL", "LIT", "XNA", "ICT", "COS", "JAC", "BZN", "MSO", "HDN",
        "EGE", "ASE", "MTJ", "GJT", "BIL", "FCA", "SUN", "GEG", "ICN", "NRT", "HND", "KIX", "PVG",
        "PEK", "HKG", "TPE", "MNL", "SIN", "BKK", "SYD", "MEL", "BNE", "AKL", "PPT", "SPN", "ROR",
        "MAJ", "KWA", "TKK", "PNI", "KSA", "LHR", "MAN", "EDI", "DUB", "SNN", "CDG", "AMS", "BRU",
        "FRA", "MUC", "ZRH", "GVA", "FCO", "MXP", "VCE", "NAP", "BCN", "MAD", "LIS", "OPO", "PMI",
        "ATH", "IST", "TLV", "AMM", "DXB", "DOH", "BOM", "DEL", "JNB", "CPT", "ACC", "LOS", "NBO",
        "YYZ", "YVR", "YUL", "YYC", "YEG", "YOW", "MEX", "CUN", "SJD", "PVR", "GDL", "MTY", "MZT",
        "ZIH", "LIR", "SJO", "PTY", "GUA", "SAL", "BZE", "RTB", "SAP", "TGU", "MBJ", "KIN", "NAS",
        "PUJ", "SDQ", "STT", "STX", "SJU", "AUA", "CUR", "SXM", "BDA", "GCM", "HAV", "BOG", "UIO",
        "GYE", "LIM", "SCL", "EZE", "GRU", "GIG", "FLN", "HGH"
    ));
}
