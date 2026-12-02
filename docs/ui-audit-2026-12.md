# Voltra interface audit — December 2026

Scope: every screen (Overview, History, Health, Settings), the shared components, the charts, both
dialogs, the snackbar messages, the session list, the three notification kinds, and the home-screen
widget (live layout and picker preview), in English and Russian, light and dark.

Version audited: `main` at the v1.0.0 release commit.

## How the audit was done, and what it could not confirm

- Every file under `app/src/main/java/dev/voltra/ui`, the widget code, the layouts, the themes and both
  string files were read in full, and each state the task lists was traced through the code: empty
  history, no data, unknown sensor values, charging and discharging, long text, large font scale,
  landscape, tablet, edge-to-edge insets, system bars, TalkBack labels and widget sizes.
- An earlier Android CI run passed build, lint, unit tests and the signature check, but the run on
  the next revision failed on a Maven Central rate limit before any hosted render, so no earlier CI
  result carries forward. Review independently rendered the widget and picker
  resources on native Android APIs 30 and 34 at the three widget sizes below, in English and Russian,
  with light/dark host backgrounds and normal/maximum font. It did not render Compose or a launcher.
- The follow-up adds a hosted API 34 capture and labels automation separately from manual device
  coverage. See [Rendered verification](#rendered-verification) for the matrix and limitations.
- Tests use the existing Robolectric, JUnit and instrumentation setup. Contrast ratios use the
  WCAG luminance formula and only cover the pairs checked by `ThemeContrastTest` and listed below.

Severity: **P0** crash or unusable, **P1** core flow broken, **P2** visible bug, **P3** polish.
Status: **fixed** in this change, or **deferred** with the reason.

## Findings

Light/dark column: `both` means the bug is the same in both themes; otherwise the theme where it shows.

| ID | Screen / state | Problem | Evidence | Theme / form factor | Sev | Status |
| --- | --- | --- | --- | --- | --- | --- |
| UI-01 | Overview note, Health warning and how-to, Settings About; en and ru | The strings `note_power_and_forecast`, `health_over_100_warning`, `health_howto_body` and `about_privacy` contain `%%` but are read with `stringResource(id)` and no arguments, which does not run `String.format`. The screen shows "2%% drop", "100%% offline", "10%% over 5 minutes". | Base `values/strings.xml:106`, `:131`, `:148`, `:241` (and the three Russian equivalents); read without arguments at base `OverviewScreen.kt:247`, `HealthScreen.kt:91` and `:184`, `SettingsScreen.kt:417`. | both, all sizes | P2 | fixed: strings are `formatted="false"` with a single `%`. Test: `StringResourcesTest` |
| UI-02 | Overview, Voltage card | The hint under Voltage reads "Current" (`metric_voltage_hint`), which in English names a different metric (the Current card is next to it). The Russian text says "Сейчас". | base `values/strings.xml:93` | both, all sizes | P2 | fixed: "Right now". Test: `StringResourcesTest` |
| UI-03 | App start with no snapshot yet; the first battery read fails | The loading screen is a spinner that never ends and has no accessible name. The retry loop runs silently every 15 s, so a user whose first read fails sees nothing change and has no way to retry. | base `VoltraApp.kt:195-204` (spinner and early return when `state.snapshot == null`); base `VoltraViewModel.kt:214-218` (`onFailure` only cleared `isRefreshing`) | both, all sizes | P2 | fixed: failure state with message and "Try again" button, spinner has a description, both inset-safe. Not unit tested (needs a failing repository); see Gaps |
| UI-04 | Settings, every toggle (continuous monitoring, background sampling, three alerts) | The `Switch` is a separate focus target without a name, so TalkBack reads "Switch, on" with no label, and only the small switch (not the row with the title and description) is tappable. | Base: `Switch` inside the row at `SettingsScreen.kt` `SettingToggleRow`. Now `SettingsScreen.kt:455-486` (`toggleable` with `Role.Switch` on the row at `:465`, `Switch(onCheckedChange = null)` at `:484`), used at `:175`, `:192`, `:245`, `:271`, `:293`. Hosted: frames `p03`/`p04` of `exerciseChangedPaths` (see Rendered verification) | both, phone and tablet | P2 | fixed: the whole row is one `toggleable` with `Role.Switch`; the switch itself is display only. Hosted check: the row is one checkable target at least 60% of the scroll width and toggles from a touch on its title. TalkBack reading is not verified |
| UI-05 | Settings, enabled charge, temperature and low-battery sliders | The sliders lacked names, then repeated thresholds in both the name and state. | `app/src/main/java/dev/voltra/ui/screens/SettingsScreen.kt:253`, `:279`, `:301` (`thresholdSemantics` at `:492`); hosted frames `08`, `10`, `11` of `renderChangedScreens` | both, en/ru, phone/tablet/landscape | P2 | fixed with translated, stable names and actual thresholds/units once in state. Hosted accessibility action coverage for each slider; manual TalkBack remains unverified. |
| UI-06 | Health, History, Settings (reached from Overview, the gear button, "Configure", "Open settings") | System Back leaves the app from any tab instead of returning to Overview. Opening Settings from a card and pressing Back exits Voltra. | `VoltraApp.kt` had no `BackHandler`; `MainActivity.kt` has no back logic | both, phone and tablet | P2 | fixed: `BackHandler` returns to Overview first |
| UI-07 | Home-screen widget and picker, 110×72, 145×91 and 180×110 dp | Detail and wordmark took the level's height. The reviewed API 34 live layout gave the level 0 dp at 110×72 and 100% font, 7 dp at 145×91 and 100%, and 0 dp at 180×110 and 200%. API 24–25 do not support native autosize. | Review frames and `app/src/main/res/layout/battery_widget.xml`, `app/src/main/res/layout/battery_widget_preview.xml`, `app/src/main/res/values/widget_styles.xml` | dark card in both system themes; en/ru; each listed size and standard/large font | P2 | fixed by giving the level a reserved, bounded line on all APIs and limiting optional detail by height. `WidgetViewsTest` checks measured level and detail bounds in the live RemoteViews and picker on APIs 30 and 34. |
| UI-08 | Overview charge gauge (100%) and Health estimate (over 100%), large font | An uncapped number can overlap the gauge or panel. The review also reproduced a regression in the scalar cap, where the nominal 48/58 sp numbers measured 39.06/44.82 dp at 200%. | `app/src/main/java/dev/voltra/ui/components/CommonComponents.kt` font cap, `ChargeGauge.kt`, `HealthScreen.kt`; Compose 1.9.1 conversion | both, phone/tablet/landscape | P2 | fixed with a cap in rendered dp and Compose's inverse nonlinear conversion. `CappedFontSizeTest` checks both numbers through 200%. |
| UI-09 | Overview readings, Russian over-voltage condition; shared Overview/History/Health metrics | At 360 dp and large font, «Повышенное напряжение» was cut off even on two lines. Other metric values and hints could be truncated by one-line cards. | `app/src/main/java/dev/voltra/ui/VoltraApp.kt` grid breakpoints and `app/src/main/java/dev/voltra/ui/components/CommonComponents.kt` `MetricCard` | both; 360 dp phone at 150% and 200%, plus wider layouts | P2 | fixed. The grid collapses to one column at large font on narrow windows and two on wide windows. Metric values can wrap without a limit, and rows retain equal heights. |
| UI-10 | Overview setup card; header; current-session summary; History session cards; Settings and detail lines | The first text in a `SpaceBetween` row has no weight, so a long title (Russian, or large font) pushes the trailing control (dismiss button, gear, duration, `100% → 100%`) out of the row or squeezes it. The header title column has the same problem next to the gear. `DetailLine` truncates a long device model to one line. | `OverviewScreen.kt` setup card and session rows, `VoltraApp.kt` header, `HistoryScreen.kt` session header, `CommonComponents.kt` `DetailLine` | both, phone, large font | P2 | fixed: the leading text takes the remaining width (`weight(1f)`), `DetailLine` allows two lines and right-aligns the value |
| UI-11 | History chart, inspect a point across refresh and expiry | Keying selection on live data cleared every readout on refresh. Retaining the old reading kept expired points and clamped their marker onto the plot edge. | `app/src/main/java/dev/voltra/ui/screens/HistoryScreen.kt` time window and `app/src/main/java/dev/voltra/ui/components/Charts.kt` selection resolution | both, all forms | P2 | fixed. Both marker and readout resolve the selected observation against current plotted data. `HistorySelectionTest` covers survival, expiry and a different sample sharing a timestamp. |
| UI-12 | Activity window with in-app and system themes mismatched; system cold-start splash | The window background behind Compose used to follow only the OS theme. The system-owned splash still uses the OS theme before activity code runs. | `app/src/main/java/dev/voltra/MainActivity.kt` theme effect; `app/src/main/res/values/themes.xml` and `values-night/themes.xml` | app dark/system light and app light/system dark | P3 | fixed for the activity window after composition. System cold-start splash deferred because it is drawn before the in-app theme is applied. |
| UI-13 | Switching between tabs | Each tab recreated its `ScrollState`, so returning to History, Health or Settings jumped to the top. | `VoltraApp.kt` `when (state.selectedTab)` with `rememberScrollState()` inside each screen | both | P3 | fixed: one scroll state per tab, hoisted into `VoltraApp` |
| UI-14 | Overview, hero panel, on battery | The state "On battery" is followed by the source line "Battery", so the same fact is shown twice (and again in the Source card and in the gauge's spoken description). | `OverviewScreen.kt` hero panel | both | P3 | fixed: the source line is shown only when plugged in |
| UI-15 | Overview current session, History session cards, Overview gauge, widget | Arrow ranges are built from `"${a}% → ${b}%"`, and the widget level, gauge level and slider values are built from `"$n%"`: hard-coded format outside the string resources. | `OverviewScreen.kt`, `HistoryScreen.kt`, `ChargeGauge.kt`, `BatteryWidget.kt` | both | P3 | fixed: `format_level_range` and `format_percent` (the notification text is left as it is) |
| UI-16 | Settings, temperature alert reset, °C and °F | The description omitted the Fahrenheit equivalent, then implied a 2 °C drop from any temperature resets the alert. At a 40 °C threshold, 44→42 °C does not reset it. | `app/src/main/java/dev/voltra/TemperatureAlert.kt` threshold reset; `app/src/main/res/values/strings.xml` and `values-ru/strings.xml` | both, en/ru, all forms | P3 | fixed. Alerts reset on a reading at least 2 °C (3.6 °F) below the configured threshold. |
| UI-17 | Russian copy | The Overview header uses the informal "Твоя батарея" while all other text uses the formal "Вы"; the voltage chip says "Вольтаж" everywhere else "Напряжение". | `values-ru/strings.xml` `header_overview`, `chart_label_voltage` | both, ru | P3 | fixed |
| UI-18 | Widget detail line | "Health 94%" reads as a measurement, but it is an estimate; the project's rule is to label estimates. | `values/strings.xml:287-288`, `values-ru/strings.xml:277-278`; picker layout `layout/battery_widget_preview.xml:15-24` | dark card | P3 | fixed: "Health ~94%" (en and ru, live widget and picker preview). The first fix left the picker at `maxLines=1`, so at the default 180×110 dp it showed `Temp …` and no estimate (see UI-37). Test: `StringResourcesTest`, `WidgetViewsTest` |
| UI-19 | Widget and window colours | Widget layouts and drawables, and both theme files, hard-code colours (`#BCF36B`, `#EEF4EA`, `#9CAB9F`, `#1B2620`, `#2E3D34`, `#F4F7F3`, `#101713`) in several files. | `layout/battery_widget*.xml`, `drawable*/widget_background.xml`, `values*/themes.xml` | both | P3 | fixed: named colour resources (`widget_*`, `window_background`); values unchanged |
| UI-20 | Settings, History & Data, Russian | The "Export history CSV" and "Clear all data" buttons share a row; the longer label wraps to two lines and the buttons end up with different heights. | Base: the two buttons in one `Row` in `SettingsScreen.kt` History & Data. Now `SettingsScreen.kt:403-427` (`height(IntrinsicSize.Min)` at `:406`, `fillMaxHeight()` on both buttons at `:413`, `:423`). Hosted: frame `p05` | both, ru and large font | P3 | fixed: equal height row. Hosted check asserts equal button heights at 360 dp, 100% and 200% font |
| UI-21 | All screens: section titles and screen header | Titles are plain text with no heading role, so TalkBack users cannot jump between sections. | `VoltraApp.kt:291` (header `heading()`), `CommonComponents.kt:104` (`SectionTitle` `heading()`) | both | P3 | fixed for the screen header and `SectionTitle`. TalkBack heading navigation is not verified |
| UI-22 | Widget with TalkBack | The level is read as a bare "84%" with no context. | `BatteryWidget.kt` | dark card | P3 | fixed: content description "Battery level 84%" (translated). Test: `WidgetViewsTest` |
| UI-23 | Dark theme: unselected filter chips, outlined buttons, text-field borders | `outline` is `#495A4F`, which is 2.1:1 against the panel colour and 2.5:1 against the background, below the 3:1 floor for borders; unselected chips almost disappear. Light theme is 3.5:1. | `Theme.kt` `VoltraDarkColorScheme.outline`; computed ratios | dark | P3 | fixed: `#6B7F70` (3.6:1 on panels, 4.2:1 on background). Test: `ThemeContrastTest` |
| UI-24 | Dates in the app vs the widget | App dates and chart labels use fixed `dd MMM, HH:mm`/`HH:mm` patterns (always 24 h), while the widget uses the system short time format. Users on a 12-hour clock see two styles. | `Formatters.kt` `dateTime`, `axisTime`; `BatteryWidget.kt` | both | P3 | deferred: needs a product decision on one date/time format across screens, charts and CSV; touches stored-export expectations |
| UI-25 | All screens, typography | Sizes are hard-coded in `sp` throughout (10, 11, 12, 13, 14, 15, 16, 17, 18, 20, 21, 22, 27, 48, 58) and do not use `MaterialTheme.typography`. | every screen file | both | P3 | deferred: moving to a type scale is a redesign, out of scope for a bug fix |
| UI-26 | History and Health chart axes, large font | Y-axis labels are 10 sp in a fixed 44 dp column. A long value such as `-1,250` can be clipped, and labels are aligned to the top or bottom rather than centred on grid lines. | `Charts.kt:109-114` (tick format), `Charts.kt:208-229` (axis column; base was a fixed 44 dp column with one-line labels) | both; 360 dp, 200% font, Current chart with −1200 and −900 mA samples | P2 | fixed. At 200% the lower tick `-1250` needs 50.49 dp (API 34 Roboto, 20 rendered dp) against 38 dp offered. The axis column now takes the width of its longest tick (minimum 44 dp); the plot and the time labels sit in one column beside it so both stay aligned. The Capacity chart axis has the same column and the same fix. Hosted check `p07` asserts the high and low ticks are whole. |
| UI-27 | Overview hero panel | The "● LIVE" badge is untranslated, the bullet is read aloud as "black circle", and it is shown while data is only refreshed every 15 s with the app open. | `values/strings.xml` `live_badge`, `OverviewScreen.kt` | both | P3 | deferred: wording of the badge is a product decision |
| UI-28 | Overview, Time to full when charged | "TIME TO FULL" shows "0 h 0 min" for a full battery that is plugged in. | `OverviewScreen.kt` `forecastMinutes` | both | P3 | deferred: copy decision (would repeat "Charged" from the line above) |
| UI-29 | Widget vs app wording | The widget says "Discharging", while the app's Overview says "On battery" for the same state. | `BatteryWidget.kt` `stateRes`, `Formatters.chargeState` | both | P3 | deferred: wording decision; widget text is tested as-is |
| UI-30 | Selected tab, dialogs and scroll after app process death | These states are not fully restored after Android kills the process. | `app/src/main/java/dev/voltra/ui/VoltraViewModel.kt` `VoltraUiState` | both, all forms | P3 | deferred. Voltra currently opens on Overview after process death. Rotation/recreation is a separate path and has not been exercised here. |
| UI-31 | Charts with TalkBack | A chart announces range and latest value only; individual points cannot be explored without touch dragging. | `Charts.kt` semantics | both | P3 | deferred: needs a custom accessibility action design |
| UI-32 | Navigation bar at 200 % font in Russian | Four items with long labels ("Настройки") may be cut or wrap on a 360 dp phone. | `VoltraApp.kt` | both, ru; unconfirmed | P3 | deferred: Material component behaviour, needs a render to judge |
| UI-33 | Overview, matching recent session but live level unavailable | An unavailable level was shown as `−1%` in the arrow range even though the gauge displayed a dash. | `app/src/main/java/dev/voltra/BatteryData.kt` missing live level, `app/src/main/java/dev/voltra/ui/screens/OverviewScreen.kt` current-session card | both, all forms | P2 | fixed. Endpoints are formatted independently as measured percentages or dashes. `OverviewLevelRangeTest` covers valid and unavailable endpoints. |
| UI-34 | History, selected temperature point | Light-theme orange value text on the readout panel was 3.33:1, below 4.5:1. | `app/src/main/java/dev/voltra/ui/components/Charts.kt` readout and `app/src/main/java/dev/voltra/ui/theme/Theme.kt`; #C85D16 on #DFE8DF | light; all forms | P3 | fixed. Readout text uses theme text colours, and the plotted series stays orange. `ThemeContrastTest` covers both foregrounds on the actual readout panel in both themes. |
| UI-35 | History and Health section headings (`SectionTitle`), Russian, 360 dp, 200% font | The subtitle took its preferred width and both texts were single-line, so `Скорость` (153 dp) next to `По сохранённым сессиям` (293 dp) in 320 dp kept about 19 dp and was ellipsized. | Base `CommonComponents.kt:85-108`; used at `HistoryScreen.kt:67-72`, `:155-158`; fixed in `CommonComponents.kt:82-136` | both, ru and large font | P2 | fixed. Both texts sit on one line only when they fit whole; otherwise the caption moves under the heading and each wraps instead of truncating. Hosted check `p06` measures both lines against the API 34 Roboto width. |
| UI-36 | Health, "Details · Estimate" card | `estimates.capacityMah` was labelled "Measured" with the hint "Capacity", although it is computed from qualifying charging sessions, while the panel above calls the same data an estimate. | `HealthScreen.kt:133-139` (now `:135`, `:137`); `BatteryData.kt:318-329`, `History.kt:142-157`; strings `metric_capacity_estimate`, `metric_capacity_hint` in both languages | both, en/ru | P2 | fixed: "Estimated capacity" / "Оценка ёмкости", hint "From charging sessions" / "По зарядкам". Known (3888 mAh) and unavailable (—) cases are checked on hosted frames `p08`/`p09`; `StringResourcesTest` guards the wording. |
| UI-37 | Widget picker at the default 180×110 dp | The picker preview inherited `maxLines=1`, so the detail read `Temp …` / `Температ…` and the health estimate was invisible although 20 dp were free under the line. | `layout/battery_widget_preview.xml:15-24` (base inherited `Widget.Voltra.Text` `maxLines=1`); `WidgetViewsTest.kt` | dark card; en/ru | P2 | fixed: the picker detail fills the height left under the level (three lines at 110 dp, one line at 72 dp where the level stays whole). `WidgetViewsTest` asserts the whole localized line, including the `~94%` estimate, at 180×110 in both languages and fonts, and that the level stays whole and inside at 110×72. |
| UI-38 | Hosted capture harness | A refresh started at launch does not set `isRefreshing`, so waiting on that flag could not stop it from replacing the fixture after installation. | Base `UiAuditScreenshotTest.kt` `installFixture`; `VoltraViewModel.kt:191-212` | n/a (test source) | P3 | fixed: installation bumps the view model's refresh revision, starts one more refresh in the same main-thread turn, and asserts for 750 ms that the fixture snapshot is the same instance. |

## Other checks and scope

- **Targets and insets, by inspection.** Material controls and the existing inset modifiers remain
  in place. The hosted captures use the activity and its production scaffold. Launcher-specific
  widget insets and rotation of an already open activity are not covered.
- **Unknown and empty states.** Unknown temperature, voltage, current, energy and cycles display a
  dash. UI-33 covers a missing live endpoint during a matching session. Empty history and missing
  CSV data retain their explanatory text.
- **Computed contrast.** Chart value text on the readout panel is 13.73:1 light and 12.29:1 dark.
  The timestamp is 5.92:1 light and 5.73:1 dark. The chart line keeps its metric colour.
- No app dependencies, permissions, network access or launcher branding changes.

## Rendered verification

The follow-up compared 144 reviewed and 144 revised native widget states at the three reported
sizes on APIs 30 and 34, in light/dark, en/ru and 100%, 150% and 200% font. The revised level
occupied its full 38 dp text line in every case, and the optional detail stayed inside the card.
Some optional detail is intentionally ellipsized. The 72 revised API 34 frames were inspected
as light/dark comparison sheets. This headless Android View probe did not run Gradle or an
emulator, and did not exercise Compose, real launcher insets or live resizing.

The Android workflow runs the required Gradle tasks and the release APK signature check. On pull
requests it also runs `.github/scripts/render-ui-audit.sh` on a hosted API 34 emulator and uploads
the `voltra-ui-audit` artifact. Treat capture output as pending until the matching run completes,
and inspect the actual PNGs, not just the workflow status. Instrumentation logs accompany the frames.
The first Android run on the previous revision failed before reaching the capture step (a Maven Central
rate limit during dependency download), so no hosted frames from earlier revisions exist, and the earlier
green run does not cover this revision.

Matrix 1, `UiAuditScreenshotTest#renderChangedScreens`: 360×800, 540×900, 720×960 and 800×360 at mdpi,
100%, 150% and 200% font, light/dark and en/ru; deterministic battery data.

| Frames | State and inspection anchor |
| --- | --- |
| 00–03 Overview | Load failure with retry, visible 100% charge gauge, full over-voltage condition, and `84% → —` in the current session |
| 04–05 History | Selected temperature value and then inspection hint after the same observation expires while two others remain |
| 06–07 Health | 108% estimate and above-100% warning |
| 08–11 Settings | Three enabled sliders, threshold descriptions and corrected bilingual temperature reset copy |
| Widget live / picker | Headline percentage and bounded detail at 110×72, 128×82, 145×91, 162×101 and 180×110 dp |

Matrix 2, `UiAuditScreenshotTest#exerciseChangedPaths`: 360×800, en/ru; app/system themes
light/light and dark/dark at 100% and 200% font, plus app dark on system light and app light on
system dark at 200%. Input is real touches and the system Back action. Each run asserts the system
night mode and that the window background follows the app theme.

| Frames | State and assertion |
| --- | --- |
| p00–p01 | Failed first read, tap "Try again", recovery from a real repository read |
| p02 | Settings, then system Back returns to Overview without leaving the app |
| (no frame) | Settings scroll position survives a visit to Health |
| p03–p04 | Switch row: one checkable target that toggles from its title (restored afterwards) |
| p05 | Export and clear buttons with equal heights and the full labels visible |
| p06 | History heading and caption whole at the visible scroll position |
| p07 | Current chart with −1200/−900 mA: high and low ticks whole |
| p08–p09 | Health "Estimated capacity" with a known value and with the unavailable dash |
| p10–p11 | Rotate the open activity to landscape and back: same tab, scroll anchor and labels |

Every capture first proves that no refresh begun earlier can replace the fixture (UI-38). Cut-label
checks compare a node's width with the API 34 Roboto advance width of its text at the rendered size;
wrapped text counts as whole. Chart ticks, headings and buttons are checked this way or by height.

### Remaining checks

- Not run: TalkBack on the Settings switches, sliders and headings; launcher-hosted widget insets and
  live resizing (a hosted check needs a bind-permission grant for an `AppWidgetHost` on the CI
  emulator, which could not be tried without running CI); mismatched-theme system starting frames
  (UI-12); dialogs, notifications and process-death restoration. The headless widget measurements do
  not stand in for launcher or Compose frames.
- The documented deferrals are UI-12 (system splash only), UI-24 (date/time consistency), UI-25 (type
  scale), UI-27 (live badge), UI-28 (full-battery forecast wording), UI-29 (state wording), UI-30
  (process-death restoration), UI-31 (non-touch chart navigation) and UI-32 (Russian navigation labels
  at maximum font). All are P3; the reasons are in the table.
