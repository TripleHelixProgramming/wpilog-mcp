/*
 * Copyright (c) 2026 Christopher Larrieu and Triple Helix Robotics
 * SPDX-License-Identifier: MIT
 */
package org.triplehelix.wpilogmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.triplehelix.wpilogmcp.game.GameData;
import org.triplehelix.wpilogmcp.game.GameKnowledgeBase;
import org.triplehelix.wpilogmcp.log.EntryInfo;
import org.triplehelix.wpilogmcp.log.LogData;
import org.triplehelix.wpilogmcp.log.TimestampedValue;
import org.triplehelix.wpilogmcp.log.struct.EnumValue;
import org.triplehelix.wpilogmcp.log.struct.UnsignedEnumValue;

/**
 * The robot's enabled and mode timeline, derived from the log's DriverStation state entries.
 *
 * <p>DriverStation values are usually logged only when they change (AdvantageKit, NetworkTables),
 * so each value holds until the next sample (sample-and-hold). A log contains any number of
 * enabled segments; an FMS match is one pattern among them, recognized only when FMS is attached
 * or the segments fit the season's match timing. Before the first DriverStation sample the state
 * is unknown, not disabled.
 *
 * <p>Entries are recognized by their leaf name — {@code Enabled}, {@code Autonomous},
 * {@code Test}, {@code FMSAttached} — under AdvantageKit's {@code /DriverStation/} or WPILib's
 * {@code DS:} prefix, AdvantageKit first, ties broken by entry id. When no boolean entries exist,
 * a control word is used: every state in one value. Its form changed with the 2027 control system
 * (Systemcore):
 *
 * <ul>
 *   <li>Until 2026, NetworkTables' {@code FMSInfo/FMSControlData}, an integer bit field.
 *   <li>From 2027, WPILib's {@code struct:ControlWord}, logged as {@code DS:controlWord} and
 *       {@code DriverStation/ControlWord} ({@code FMSInfo/ControlWord} in the first alphas). Its
 *       fields are read by name through the schema the log records, and its {@code robotMode} by
 *       the schema's label, so a change of bit positions or numbers is followed.
 * </ul>
 *
 * <p>AdvantageKit for 2027 still logs {@code Enabled}, but one {@code RobotMode} string in place
 * of {@code Autonomous} and {@code Test}. 2027 calls the test mode "utility"; it is
 * {@link Mode#TEST} here, so a scope or a comparison means the same in logs of either year.
 *
 * @since 0.9.0
 */
public final class MatchTimeline {

  /** Robot state over a segment. */
  public enum State { ENABLED, DISABLED, UNKNOWN }

  /** Robot mode over an enabled segment. */
  public enum Mode {
    AUTO, TELEOP, TEST, UNKNOWN;

    /**
     * The mode a 2027 {@code RobotMode} name stands for, in either case: WPILib's struct labels
     * ({@code teleoperated}) or AdvantageKit's enum names ({@code TELEOPERATED}). "Utility" was
     * "test" in the first alphas. Any other name, or none, is unknown.
     */
    static Mode ofRobotMode(String name) {
      if (name == null) return UNKNOWN;
      return switch (name.toLowerCase(Locale.ROOT)) {
        case "autonomous" -> AUTO;
        case "teleoperated" -> TELEOP;
        case "utility", "test" -> TEST;
        default -> UNKNOWN;
      };
    }
  }

  /** Why a segment ended. */
  public enum EndReason {
    /** The robot was disabled. */
    DISABLED,
    /** The robot was enabled. */
    ENABLED,
    /** The robot changed mode while enabled. */
    MODE_CHANGE,
    /** DriverStation data starts (the end of an unknown-state segment). */
    DS_DATA,
    /** The log ends. */
    LOG_END
  }

  /** A maximal interval of constant state (and mode, when enabled). */
  public record Segment(double start, double end, State state, Mode mode, EndReason endReason) {
    public double duration() {
      return Math.max(0.0, end - start);
    }

    public boolean contains(double t) {
      return t >= start && (t < end || (endReason == EndReason.LOG_END && t <= end));
    }

    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("start", start);
      o.addProperty("end", end);
      o.addProperty("duration", duration());
      o.addProperty("state", state.name().toLowerCase(Locale.ROOT));
      if (state == State.ENABLED) o.addProperty("mode", mode.name().toLowerCase(Locale.ROOT));
      o.addProperty("end_reason", endReason.name().toLowerCase(Locale.ROOT));
      return o;
    }
  }

  /** A season and where the year came from. */
  public record Season(int year, String basis) {}

  /**
   * An FMS match (or a practice run that follows match timing) found among the segments.
   *
   * @param auto The autonomous segment, or null if the robot was not enabled in autonomous
   * @param teleop The teleop segment
   * @param endgameStart Endgame start derived from the season's timing, or null when the teleop
   *     segment is incomplete or the season is unknown
   * @param basis {@code fms_attached}, or {@code mode_sequence} (no FMS: an autonomous segment of
   *     roughly the season's length followed within seconds by teleop)
   * @param complete Whether teleop ended in a disable at about the season's teleop length
   */
  public record Match(Segment auto, Segment teleop, Double endgameStart, String basis,
      boolean complete) {}

  /**
   * Which entries the timeline was built from.
   *
   * @param robotMode AdvantageKit's 2027 {@code RobotMode} string, when no autonomous entry exists
   * @param controlWord The control word, in its 2026 (integer) or 2027 (struct) form
   */
  public record Sources(String enabled, String autonomous, String test, String robotMode,
      String fmsAttached, String controlWord, List<String> ignored) {

    /** Every entry the timeline reads, without the roles the log lacks. */
    List<String> entries() {
      return Stream.of(enabled, autonomous, test, robotMode, fmsAttached, controlWord)
          .filter(Objects::nonNull).toList();
    }
  }

  /** One control word, in whichever form; a state the word does not give is null or unknown. */
  private record ControlWord(Boolean enabled, Mode mode, Boolean fmsAttached) {
    static final ControlWord UNREADABLE = new ControlWord(null, Mode.UNKNOWN, null);

    static ControlWord of(Object value) {
      if (value instanceof Number n) {
        long w = n.longValue();
        return new ControlWord((w & 1) != 0,
            (w & 4) != 0 ? Mode.TEST : (w & 2) != 0 ? Mode.AUTO : Mode.TELEOP, (w & 16) != 0);
      }
      if (value instanceof Map<?, ?> fields) {
        return new ControlWord(fields.get("enabled") instanceof Boolean b ? b : null,
            Mode.ofRobotMode(label(fields.get("robotMode"))),
            fields.get("fmsAttached") instanceof Boolean b ? b : null);
      }
      return UNREADABLE;
    }

    /** An enum field's label; an unsigned one keeps its own type when read for exact values. */
    private static String label(Object field) {
      if (field instanceof EnumValue e) return e.label();
      return field instanceof UnsignedEnumValue e ? e.label() : null;
    }
  }

  private static final double MODE_SETTLE_SEC = 0.25;
  private static final double AUTO_MIN_FRACTION = 0.5;
  private static final double AUTO_MAX_FRACTION = 1.5;
  private static final double TELEOP_TOLERANCE_SEC = 5.0;
  private static final double GAP_TOLERANCE_SEC = 5.0;
  private static final double DEFAULT_AUTO_SEC = 15.0;
  private static final double DEFAULT_DELAY_SEC = 3.0;
  private static final double DEFAULT_TELEOP_SEC = 135.0;

  private final Sources sources;
  private final List<TimestampedValue> enabledValues;
  private final List<TimestampedValue> autoValues;
  private final List<TimestampedValue> testValues;
  private final List<TimestampedValue> modeValues;
  private final List<TimestampedValue> fmsValues;
  private final List<TimestampedValue> controlValues;
  private final boolean stateFromControl;
  private final List<Segment> segments;
  private final List<Match> matches;
  private final Season season;
  private final GameData game;

  private MatchTimeline(LogData log) {
    this.sources = sourcesOf(log);
    this.enabledValues = values(log, sources.enabled());
    this.autoValues = values(log, sources.autonomous());
    this.testValues = values(log, sources.test());
    this.modeValues = values(log, sources.robotMode());
    this.fmsValues = values(log, sources.fmsAttached());
    this.controlValues = values(log, sources.controlWord());
    // The control word decides enabled state and mode only when no boolean entry does, and only
    // when it can be read: a struct whose schema the log lost says nothing
    this.stateFromControl = enabledValues.isEmpty()
        && controlValues.stream().anyMatch(tv -> ControlWord.of(tv.value()).enabled() != null);
    this.season = seasonOf(log);
    GameData g = null;
    try {
      g = GameKnowledgeBase.getInstance().getGame(season.year());
    } catch (Exception ignoredException) {
      // no game data for this season
    }
    this.game = g;
    this.segments = buildSegments(log.minTimestamp(), log.maxTimestamp());
    this.matches = findMatches();
  }

  /** Resolve declarations without decoding a timeline just to select a role. */
  static Sources sourcesOf(LogData log) {
    var enabled = findBoolean(log, "enabled");
    var auto = findBoolean(log, "autonomous");
    var test = findBoolean(log, "test");
    // One mode entry decides: RobotMode only where Autonomous is not logged
    var mode = auto.isPresent() ? Optional.<String>empty() : findRobotMode(log);
    var fms = findBoolean(log, "fmsattached");
    String control = findControlWord(log).orElse(null);
    var ignored = new ArrayList<String>();
    for (var leaf : List.of("enabled", "autonomous", "test", "fmsattached")) {
      var all = candidates(log, leaf);
      if (all.size() > 1) all.subList(1, all.size()).forEach(e -> ignored.add(e.name()));
    }
    return new Sources(enabled.orElse(null), auto.orElse(null), test.orElse(null),
        mode.orElse(null), fms.orElse(null), control, List.copyOf(ignored));
  }

  /** Builds the timeline for a log. */
  public static MatchTimeline of(LogData log) {
    return new MatchTimeline(log);
  }

  // ==================== accessors ====================

  public Sources sources() {
    return sources;
  }

  /** Whether any entry told us the robot's enabled state. */
  public boolean hasEnabledData() {
    return !enabledValues.isEmpty() || stateFromControl;
  }

  /** Whether the log has an autonomous-mode entry at all. */
  public boolean hasAutonomousData() {
    return !modeHistory().isEmpty();
  }

  /** The entry the mode of enabled segments comes from, or empty when nothing records it. */
  public Optional<String> modeSource() {
    if (stateFromControl) return Optional.of(sources.controlWord());
    return Optional.ofNullable(sources.autonomous() != null ? sources.autonomous()
        : sources.robotMode());
  }

  private List<TimestampedValue> modeHistory() {
    if (stateFromControl) return controlValues;
    return sources.autonomous() != null ? autoValues : modeValues;
  }

  /** Whether autonomous mode was ever recorded, enabled or not. */
  public boolean autonomousEverTrue() {
    return modeHistory().stream().anyMatch(tv -> modeOf(tv.value()) == Mode.AUTO);
  }

  /** Number of samples of the entry the mode comes from ({@link #modeSource}). */
  public int autonomousSampleCount() {
    return modeHistory().size();
  }

  /** The mode one sample of {@link #modeHistory} gives, whichever entry that is. */
  private static Mode modeOf(Object value) {
    if (value instanceof Boolean autonomous) return autonomous ? Mode.AUTO : Mode.TELEOP;
    if (value instanceof String name) return Mode.ofRobotMode(name);
    return ControlWord.of(value).mode();
  }

  public List<Segment> segments() {
    return segments;
  }

  public List<Segment> enabledSegments() {
    return segments.stream().filter(s -> s.state() == State.ENABLED).toList();
  }

  public List<Match> matches() {
    return matches;
  }

  public Season season() {
    return season;
  }

  public Optional<GameData> game() {
    return Optional.ofNullable(game);
  }

  /** The robot's state at {@code t}, with sample-and-hold; unknown before any data. */
  public State stateAt(double t) {
    Boolean enabled = enabledAt(t);
    if (enabled == null) return State.UNKNOWN;
    return enabled ? State.ENABLED : State.DISABLED;
  }

  /** The robot's mode at {@code t} (meaningful while enabled). */
  public Mode modeAt(double t) {
    if (!stateFromControl && Boolean.TRUE.equals(ToolUtils.getValueAtTimeZoh(testValues, t))) {
      return Mode.TEST;
    }
    return modeOf(ToolUtils.getValueAtTimeZoh(modeHistory(), t));
  }

  /**
   * Whether a log's Driver Station state has a 2027 form, which only robot code for that year's
   * control system (Systemcore) writes.
   */
  static boolean isFrom2027(LogData log) {
    var sources = sourcesOf(log);
    return sources.robotMode() != null || sources.controlWord() != null
        && CONTROL_WORD_TYPE.equals(log.entries().get(sources.controlWord()).type());
  }

  /** Whether FMS was attached at {@code t}, or null when the log does not say. */
  public Boolean fmsAttachedAt(double t) {
    if (!fmsValues.isEmpty()) {
      var v = ToolUtils.getValueAtTimeZoh(fmsValues, t);
      return v instanceof Boolean b ? b : null;
    }
    return ControlWord.of(ToolUtils.getValueAtTimeZoh(controlValues, t)).fmsAttached();
  }

  private Boolean enabledAt(double t) {
    if (!enabledValues.isEmpty()) {
      var v = ToolUtils.getValueAtTimeZoh(enabledValues, t);
      return v instanceof Boolean b ? b : null;
    }
    return ControlWord.of(ToolUtils.getValueAtTimeZoh(controlValues, t)).enabled();
  }

  // ==================== construction ====================

  /** Boolean DriverStation entries whose leaf name is {@code leaf}, best first. */
  static List<EntryInfo> candidates(LogData log, String leaf) {
    return log.entries().values().stream()
        .filter(e -> "boolean".equals(e.type()))
        .filter(e -> leafName(e.name()).equals(leaf))
        .filter(e -> ToolUtils.isDsEntry(e.name().toLowerCase(Locale.ROOT)))
        .sorted(Comparator.comparingInt((EntryInfo e) -> e.name().startsWith("DS:") ? 1 : 0)
            .thenComparingInt(EntryInfo::id))
        .toList();
  }

  static Optional<String> findBoolean(LogData log, String leaf) {
    return candidates(log, leaf).stream().map(EntryInfo::name).findFirst();
  }

  /** AdvantageKit's 2027 mode entry: the string {@code /DriverStation/RobotMode}. */
  private static Optional<String> findRobotMode(LogData log) {
    return log.entries().values().stream()
        .filter(e -> "string".equals(e.type()))
        .filter(e -> e.name().toLowerCase(Locale.ROOT).endsWith("/driverstation/robotmode"))
        .min(Comparator.comparingInt(EntryInfo::id))
        .map(EntryInfo::name);
  }

  static final String CONTROL_WORD_TYPE = "struct:ControlWord";

  /**
   * The control word's convention rank, or -1: 0 for WPILib's own log entry, 1 for its
   * NetworkTables copy (both 2027), 2 for the integer until 2026.
   */
  private static int controlWordRank(EntryInfo e) {
    var name = e.name().toLowerCase(Locale.ROOT);
    if (CONTROL_WORD_TYPE.equals(e.type())) {
      if (name.equals("ds:controlword")) return 0;
      return name.endsWith("driverstation/controlword") || name.endsWith("fmsinfo/controlword")
          ? 1 : -1;
    }
    return "int64".equals(e.type()) && name.endsWith("fmsinfo/fmscontroldata") ? 2 : -1;
  }

  static Optional<String> findControlWord(LogData log) {
    return log.entries().values().stream()
        .filter(e -> controlWordRank(e) >= 0)
        .min(Comparator.comparingInt(MatchTimeline::controlWordRank)
            .thenComparingInt(EntryInfo::id))
        .map(EntryInfo::name);
  }

  /** The last path segment of an entry name, lower-cased ("DS:enabled" → "enabled"). */
  static String leafName(String name) {
    int cut = Math.max(name.lastIndexOf('/'), name.lastIndexOf(':'));
    return name.substring(cut + 1).toLowerCase(Locale.ROOT);
  }

  private static List<TimestampedValue> values(LogData log, String name) {
    if (name == null) return List.of();
    var v = log.values().get(name);
    return v == null ? List.of() : v;
  }

  private List<Segment> buildSegments(double logStart, double logEnd) {
    var result = new ArrayList<Segment>();
    if (logEnd < logStart) return result;
    var boundaries = new TreeSet<Double>();
    for (var list : List.of(enabledValues, autoValues, testValues, modeValues,
        stateFromControl ? controlValues : List.<TimestampedValue>of())) {
      for (var tv : list) {
        if (tv.timestamp() > logStart && tv.timestamp() < logEnd) boundaries.add(tv.timestamp());
      }
    }
    boundaries.add(logEnd);

    // Raw intervals of constant (state, mode)
    var raw = new ArrayList<Segment>();
    double cursor = logStart;
    for (double next : boundaries) {
      if (next <= cursor) continue;
      var state = stateAt(cursor);
      var mode = state == State.ENABLED ? modeAt(cursor) : Mode.UNKNOWN;
      if (!raw.isEmpty()) {
        var last = raw.get(raw.size() - 1);
        if (last.state() == state && last.mode() == mode) {
          raw.set(raw.size() - 1, new Segment(last.start(), next, state, mode, null));
          cursor = next;
          continue;
        }
      }
      raw.add(new Segment(cursor, next, state, mode, null));
      cursor = next;
    }
    if (raw.isEmpty()) {
      raw.add(new Segment(logStart, logEnd, stateAt(logStart),
          stateAt(logStart) == State.ENABLED ? modeAt(logStart) : Mode.UNKNOWN, null));
    }

    // A mode flag that changes just after an enable or just before a disable (logging order)
    // is not a mode change: fold an enabled sliver shorter than MODE_SETTLE_SEC into the
    // adjacent enabled segment (the following one if there is one, else the preceding one).
    var settled = new ArrayList<Segment>();
    for (int i = 0; i < raw.size(); i++) {
      var s = raw.get(i);
      if (s.state() == State.ENABLED && s.duration() < MODE_SETTLE_SEC) {
        if (i + 1 < raw.size() && raw.get(i + 1).state() == State.ENABLED) {
          var next = raw.get(i + 1);
          raw.set(i + 1, new Segment(s.start(), next.end(), next.state(), next.mode(), null));
          continue;
        }
        if (!settled.isEmpty() && settled.get(settled.size() - 1).state() == State.ENABLED) {
          var prev = settled.remove(settled.size() - 1);
          settled.add(new Segment(prev.start(), s.end(), prev.state(), prev.mode(), null));
          continue;
        }
      }
      if (!settled.isEmpty()) {
        var prev = settled.get(settled.size() - 1);
        if (prev.state() == s.state() && prev.mode() == s.mode()) {
          settled.set(settled.size() - 1, new Segment(prev.start(), s.end(), s.state(), s.mode(),
              null));
          continue;
        }
      }
      settled.add(s);
    }

    // A transition logged exactly at the last timestamp ends the final segment (it has no
    // duration of its own, so it is not a segment)
    var endState = stateAt(logEnd);
    var endMode = endState == State.ENABLED ? modeAt(logEnd) : Mode.UNKNOWN;
    for (int i = 0; i < settled.size(); i++) {
      var s = settled.get(i);
      EndReason reason;
      if (i == settled.size() - 1) {
        reason = endState == s.state() && endMode == s.mode() ? EndReason.LOG_END
            : transition(s.state(), endState);
      } else {
        reason = transition(s.state(), settled.get(i + 1).state());
      }
      result.add(new Segment(s.start(), s.end(), s.state(), s.mode(), reason));
    }
    return List.copyOf(result);
  }

  private static EndReason transition(State from, State to) {
    if (from == State.UNKNOWN) return EndReason.DS_DATA;
    if (from == State.ENABLED) {
      return to == State.ENABLED ? EndReason.MODE_CHANGE : EndReason.DISABLED;
    }
    return to == State.ENABLED ? EndReason.ENABLED : EndReason.DS_DATA;
  }

  // ==================== events ====================

  /** A state or mode transition, for timelines. */
  public record Event(double timestamp, String type, String category, String source,
      boolean initial) {
    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("timestamp", timestamp);
      o.addProperty("type", type);
      o.addProperty("category", category);
      if (source != null) o.addProperty("source", source);
      if (initial) o.addProperty("initial", true);
      return o;
    }
  }

  /**
   * Transitions between segments: ENABLED/DISABLED ({@code robot_state}) and
   * AUTO_START/TELEOP_START/TEST_START ({@code match_phase}, when the mode is known). The state at
   * the start of the log is reported once, marked {@code initial}.
   *
   * @param start Window start (inclusive), or null
   * @param end Window end (inclusive), or null
   */
  public List<Event> events(Double start, Double end) {
    var out = new ArrayList<Event>();
    String stateSource = sources.enabled() != null ? sources.enabled() : sources.controlWord();
    String modeSource = modeSource().orElse(null);
    State prevState = State.UNKNOWN;
    Mode prevMode = Mode.UNKNOWN;
    boolean first = true;
    for (var s : segments) {
      if (s.state() != State.UNKNOWN) {
        addTransition(out, s.start(), prevState, prevMode, s.state(), s.mode(), stateSource,
            modeSource, first && prevState == State.UNKNOWN, start, end);
        first = false;
      }
      prevState = s.state();
      prevMode = s.mode();
    }
    if (!segments.isEmpty()) {
      var last = segments.get(segments.size() - 1);
      if (last.endReason() != EndReason.LOG_END) {
        var endState = stateAt(last.end());
        var endMode = endState == State.ENABLED ? modeAt(last.end()) : Mode.UNKNOWN;
        addTransition(out, last.end(), last.state(), last.mode(), endState, endMode, stateSource,
            modeSource, false, start, end);
      }
    }
    return out;
  }

  private static void addTransition(List<Event> out, double t, State fromState, Mode fromMode,
      State toState, Mode toMode, String stateSource, String modeSource, boolean initial,
      Double start, Double end) {
    if ((start != null && t < start) || (end != null && t > end)) return;
    if (toState != fromState && toState != State.UNKNOWN) {
      out.add(new Event(t, toState == State.ENABLED ? "ENABLED" : "DISABLED", "robot_state",
          stateSource, initial));
    }
    if (toState == State.ENABLED && toMode != Mode.UNKNOWN
        && (fromState != State.ENABLED || fromMode != toMode)) {
      out.add(new Event(t, toMode.name() + "_START", "match_phase", modeSource, false));
    }
  }

  private double autoSec() {
    return game != null ? game.autoDurationSec() : DEFAULT_AUTO_SEC;
  }

  private double delaySec() {
    return game != null ? game.autoToTeleopDelaySec() : DEFAULT_DELAY_SEC;
  }

  private double teleopSec() {
    return game != null ? game.teleopDurationSec() : DEFAULT_TELEOP_SEC;
  }

  private List<Match> findMatches() {
    var enabled = enabledSegments();
    var found = new ArrayList<Match>();
    for (int i = 0; i < enabled.size(); i++) {
      var a = enabled.get(i);
      if (a.mode() != Mode.AUTO) continue;
      boolean fms = Boolean.TRUE.equals(fmsAttachedAt(a.start()));
      Segment teleop = null;
      if (i + 1 < enabled.size()) {
        var t = enabled.get(i + 1);
        // The field starts teleop on its schedule, however early the robot stopped being enabled
        // in autonomous, so there the schedule counts from the autonomous start too
        boolean follows = t.start() - a.end() <= delaySec() + GAP_TOLERANCE_SEC
            || fms && Boolean.TRUE.equals(fmsAttachedAt(t.start()))
                && t.start() - a.start() <= autoSec() + delaySec() + GAP_TOLERANCE_SEC;
        if (t.mode() == Mode.TELEOP && follows) teleop = t;
      }
      if (teleop == null) continue;
      // Without FMS, an autonomous segment of roughly the season's length followed at once by
      // teleop is a match run (DS practice mode, or a scrimmage); a short test of an auto
      // routine is not.
      boolean autoFits = a.duration() >= AUTO_MIN_FRACTION * autoSec()
          && a.duration() <= AUTO_MAX_FRACTION * autoSec();
      if (!fms && !autoFits) continue;
      found.add(match(a, teleop, fms ? "fms_attached" : "mode_sequence"));
      i++; // the teleop segment belongs to this match
    }
    // An FMS match in which the robot was not enabled for autonomous
    for (var t : enabled) {
      if (t.mode() != Mode.TELEOP || !Boolean.TRUE.equals(fmsAttachedAt(t.start()))) continue;
      boolean used = found.stream().anyMatch(m -> m.teleop() == t);
      if (!used && Math.abs(t.duration() - teleopSec()) <= TELEOP_TOLERANCE_SEC) {
        found.add(match(null, t, "fms_attached"));
      }
    }
    found.sort(Comparator.comparingDouble(m -> m.teleop().start()));
    return List.copyOf(found);
  }

  private Match match(Segment auto, Segment teleop, String basis) {
    boolean complete = teleop.endReason() == EndReason.DISABLED
        && Math.abs(teleop.duration() - teleopSec()) <= TELEOP_TOLERANCE_SEC;
    Double endgame = null;
    if (complete && game != null) {
      double start = teleop.end() - game.endgameStartBeforeEndSec();
      if (start > teleop.start()) endgame = start;
    }
    return new Match(auto, teleop, endgame, basis, complete);
  }

  // ==================== season ====================

  private static final Pattern YEAR = Pattern.compile("(20\\d{2})");

  /**
   * The season a log is from. The log's own wall clock comes first (AdvantageKit's
   * {@code /SystemStats/EpochTimeMicros}, or {@code EpochTime} for 2027, and WPILib's
   * {@code systemTime}), then the build date in
   * {@code /RealMetadata/BuildDate}, then a year in the file name, then the current year.
   */
  public static Season seasonOf(LogData log) {
    for (var name : List.of("/SystemStats/EpochTimeMicros", "/SystemStats/EpochTime",
        "systemTime")) {
      var values = log.values().get(name);
      if (values == null) continue;
      for (int i = values.size() - 1; i >= 0; i--) {
        if (values.get(i).value() instanceof Number micros) {
          int year = Instant.ofEpochMilli(micros.longValue() / 1000).atZone(ZoneOffset.UTC).getYear();
          if (year >= 2020 && year <= 2099) return new Season(year, "log_clock:" + name);
        }
      }
    }
    for (var e : log.entries().values()) {
      if (!e.name().endsWith("/BuildDate") || !"string".equals(e.type())) continue;
      var values = log.values().get(e.name());
      if (values == null || values.isEmpty()) continue;
      var m = YEAR.matcher(String.valueOf(values.get(0).value()));
      if (m.find()) return new Season(Integer.parseInt(m.group(1)), "build_date:" + e.name());
    }
    if (log.path() != null) {
      var fileName = java.nio.file.Path.of(log.path()).getFileName();
      // A four-digit number in a file name is a season only when it is a plausible one: a team
      // number such as 2056 is not (the current year plus one is the latest possible season)
      var m = YEAR.matcher(fileName == null ? log.path() : fileName.toString());
      while (m.find()) {
        int year = Integer.parseInt(m.group(1));
        if (year >= 2020 && year <= java.time.Year.now().getValue() + 1) {
          return new Season(year, "file_name");
        }
      }
    }
    return new Season(java.time.Year.now().getValue(), "current_year");
  }

  // ==================== JSON ====================

  /** Segments as a JSON array. */
  public JsonArray segmentsJson() {
    var array = new JsonArray();
    segments.forEach(s -> array.add(s.toJson()));
    return array;
  }

  /** A match as JSON, with the timing values it was judged against. */
  public JsonObject matchJson(Match m) {
    var o = new JsonObject();
    if (m.auto() != null) o.add("autonomous", phase(m.auto().start(), m.auto().end()));
    o.add("teleop", phase(m.teleop().start(), m.teleop().end()));
    if (m.endgameStart() != null) {
      var endgame = phase(m.endgameStart(), m.teleop().end());
      endgame.addProperty("basis", "game_timing");
      o.add("endgame", endgame);
    }
    o.addProperty("basis", m.basis());
    o.addProperty("complete", m.complete());
    var expected = new JsonObject();
    expected.addProperty("season", season.year());
    expected.addProperty("auto_sec", autoSec());
    expected.addProperty("teleop_sec", teleopSec());
    expected.addProperty("source", game != null ? "game_data" : "default");
    o.add("expected_timing", expected);
    return o;
  }

  static JsonObject phase(double start, double end) {
    var o = new JsonObject();
    o.addProperty("start", start);
    o.addProperty("end", end);
    o.addProperty("duration", Math.max(0.0, end - start));
    return o;
  }
}
