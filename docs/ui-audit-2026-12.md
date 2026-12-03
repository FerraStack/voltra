# Voltra interface audit — December 2026

Scope: every screen (Overview, History, Health, Settings), the shared components, the charts, both
dialogs, the snackbar messages, the session list, the three notification kinds, and the home-screen
widget (live layout and picker preview), in English and Russian, light and dark.

Version audited: `main` at the v1.0.0 release commit (`3421fa4`). Every source cite names its revision and
resolves with `git show <revision>:<path>`:

- **base** is `3421fa4`, the release commit; a file that did not exist there is said not to.
- A short hash (`125007f`, `b114ccf`, `cbd104e`, `a6bca54`, `f716818`) is a commit of this pull request that a row
  describes: the code a review judged or an intermediate fix. `f716818` is the head that the latest review judged.
- **now** (or a bare path with line numbers) is the head of this pull request.

"Hosted" frames and checks run only in the CI job of the pull request. The frame names in this document are
what the tests write, so they are *planned* until a run proves them: a frame is *produced* only when it is in
that run's `voltra-ui-audit` artifact, and the script fails the job unless the exact frame counts are present.
No hosted run has completed on any revision of this change yet, so no frame is produced as of this writing:
the latest Android run (on `f716818`) failed at test dependency resolution (HTTP 429 from Maven Central, on
a dependency this change does not touch) before a unit test, the emulator or any frame ran, and it uploaded
no artifact. The frames of the head that carries the fixes after it are to be listed from that run's artifact.

## How the audit was done, and what it could not confirm

- Every file under `app/src/main/java/dev/voltra/ui`, the widget code, the layouts, the themes and both
  string files were read in full, and each state the task lists was traced through the code: empty
  history, no data, unknown sensor values, charging and discharging, long text, large font scale,
  landscape, tablet, edge-to-edge insets, system bars, TalkBack labels and widget sizes.
- Earlier Android CI runs never produced hosted frames: one failed on a Maven Central rate limit, and the
  following ones failed before instrumentation because the emulator could not start (first an `adb`
  wait timeout, then `Unknown AVD name`, the AVD being created in a different directory from the one the
  emulator searched). No earlier CI result carries forward. Review independently rendered the widget and picker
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
| UI-03 | App start with no snapshot yet; the first battery read fails | The loading screen is a spinner that never ends and has no accessible name. The retry loop runs silently every 15 s, so a user whose first read fails sees nothing change and has no way to retry. | base `VoltraApp.kt:195-204` (spinner and early return when `state.snapshot == null`); base `VoltraViewModel.kt:214-218` (`onFailure` only cleared `isRefreshing`) | both, all sizes | P2 | fixed: failure state with message and "Try again" button (`VoltraApp.kt:222-236`), spinner has a description. Hosted `p00`/`p01`: the view model's own first read made to fail through `VoltraViewModel.startupSource`, one retry that still fails (the failure stays), then a retry that installs the snapshot |
| UI-04 | Settings, every toggle (continuous monitoring, background sampling, three alerts) | The `Switch` is a separate focus target without a name, so TalkBack reads "Switch, on" with no label, and only the small switch (not the row with the title and description) is tappable. | Base: `Switch` inside the row at `SettingsScreen.kt` `SettingToggleRow`. Now `SettingsScreen.kt:455-486` (`toggleable` with `Role.Switch` on the row at `:465`, `Switch(onCheckedChange = null)` at `:484`), used at `:175`, `:192`, `:245`, `:271`, `:293`. Hosted: frames `p03`/`p04` of `exerciseChangedPaths` (see Rendered verification) | both, phone and tablet | P2 | fixed: the whole row is one `toggleable` with `Role.Switch`; the switch itself is display only. Hosted check: the row is one checkable target at least 60% of the scroll width and toggles from a touch on its title. TalkBack reading is not verified |
| UI-05 | Settings, enabled charge, temperature and low-battery sliders | The sliders lacked names, then repeated thresholds in both the name and state. | `app/src/main/java/dev/voltra/ui/screens/SettingsScreen.kt:253`, `:279`, `:301` (`thresholdSemantics` at `:492`); hosted frames `08`, `10`, `11` of `renderChangedScreens` | both, en/ru, phone/tablet/landscape | P2 | fixed with translated, stable names and actual thresholds/units once in state. Hosted accessibility action coverage for each slider; manual TalkBack remains unverified. |
| UI-06 | Health, History, Settings (reached from Overview, the gear button, "Configure", "Open settings") | System Back leaves the app from any tab instead of returning to Overview. Opening Settings from a card and pressing Back exits Voltra. | Base: `git grep BackHandler 3421fa4 -- app/src/main` has no match in `VoltraApp.kt` or `MainActivity.kt`. Now `VoltraApp.kt:111` (enabled off Overview). Hosted frame `p02`: the system Back action from Settings returns to Overview and the activity keeps running | both, phone and tablet | P2 | fixed: `BackHandler` returns to Overview first |
| UI-07 | Home-screen widget and picker, 110×72, 145×91 and 180×110 dp | Detail and wordmark took the level's height. The reviewed API 34 live layout gave the level 0 dp at 110×72 and 100% font, 7 dp at 145×91 and 100%, and 0 dp at 180×110 and 200%. API 24–25 do not support native autosize. | Review frames and `app/src/main/res/layout/battery_widget.xml`, `app/src/main/res/layout/battery_widget_preview.xml`, `app/src/main/res/values/widget_styles.xml` | dark card in both system themes; en/ru; each listed size and standard/large font | P2 | fixed by giving the level a reserved, bounded line on all APIs and limiting optional detail by height. `WidgetViewsTest` checks measured level and detail bounds in the live RemoteViews and picker on APIs 30 and 34. |
| UI-08 | Overview charge gauge (100%) and Health estimate (over 100%), large font | An uncapped number can overlap the gauge or panel. The review also reproduced a regression in the scalar cap, where the nominal 48/58 sp numbers measured 39.06/44.82 dp at 200%. | `CommonComponents.kt:40-45` (`cappedFontSize`), used at `ChargeGauge.kt:37` (48 sp, 1.2×) and `HealthScreen.kt:76` (58 sp, 1.3×); Compose 1.9.1 conversion | both, phone/tablet/landscape | P2 | fixed with a cap in rendered dp and Compose's inverse nonlinear conversion. `CappedFontSizeTest` checks both numbers through 200%. |
| UI-09 | Overview readings, Russian over-voltage condition; shared Overview/History/Health metrics | At 360 dp and large font, «Повышенное напряжение» was cut off even on two lines. Other metric values and hints could be truncated by one-line cards. | `VoltraApp.kt:257-262` (`metricColumns`), `CommonComponents.kt:139-173` (`MetricCard`) and `:175-` (`MetricRow`) | both; 360 dp phone at 150% and 200%, plus wider layouts | P2 | fixed. The grid collapses to one column at large font on narrow windows and two on wide windows. Metric values can wrap without a limit, and rows retain equal heights. |
| UI-10 | Overview setup card; header; current-session summary; History session cards; Settings and detail lines | The first text in a `SpaceBetween` row has no weight, so a long title (Russian, or large font) pushes the trailing control (dismiss button, gear, duration, `100% → 100%`) out of the row or squeezes it. The header title column has the same problem next to the gear. `DetailLine` truncates a long device model to one line. | `OverviewScreen.kt:93-103` (setup card), `:128-133` and `:268-273` (session rows), `:309-314`; `VoltraApp.kt:278` (header title column); `HistoryScreen.kt:236-240` (session header); `CommonComponents.kt:232-262` (`DetailLine`, `maxLines = 2` at `:249`, `:260`) | both, phone, large font | P2 | fixed: the leading text takes the remaining width (`weight(1f)`), `DetailLine` allows two lines and right-aligns the value |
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
| UI-21 | All screens: section titles and screen header | Titles are plain text with no heading role, so TalkBack users cannot jump between sections. | `VoltraApp.kt:291` (header `heading()`), `CommonComponents.kt:105` (`SectionTitle`), and now the six Settings group titles: `SectionLabel(isHeading = true)` at `CommonComponents.kt:68-81`, used at `SettingsScreen.kt:104`, `:173`, `:210`, `:316`, `:373`, `:432`. Hosted check in `exerciseChangedPaths`: each of the six titles is an accessibility heading | both | P3 | fixed for the screen header, `SectionTitle` and the Settings groups. The small card captions on Overview, History and Health (`SectionLabel` without `isHeading`) stay plain text on purpose: each names one card, not a section. TalkBack heading navigation itself is not verified |
| UI-22 | Widget with TalkBack | The level is read as a bare "84%" with no context. | `BatteryWidget.kt:76` (`setContentDescription(R.id.widget_level, …)`); `WidgetViewsTest.levelHasAnAccessibleName` | dark card | P3 | fixed: content description "Battery level 84%" (translated). Test: `WidgetViewsTest` |
| UI-23 | Dark theme: unselected filter chips, outlined buttons, text-field borders | `outline` is `#495A4F`, which is 2.1:1 against the panel colour and 2.5:1 against the background, below the 3:1 floor for borders; unselected chips almost disappear. Light theme is 3.5:1. | `Theme.kt` `VoltraDarkColorScheme.outline`; computed ratios | dark | P3 | fixed: `#6B7F70` (3.6:1 on panels, 4.2:1 on background). Test: `ThemeContrastTest` |
| UI-24 | Dates in the app vs the widget | App dates and chart labels use fixed `dd MMM, HH:mm`/`HH:mm` patterns (always 24 h), while the widget uses the system short time format. Users on a 12-hour clock see two styles. | `Formatters.kt` `dateTime`, `axisTime`; `BatteryWidget.kt` | both | P3 | deferred: needs a product decision on one date/time format across screens, charts and CSV; touches stored-export expectations |
| UI-25 | All screens, typography | Sizes are hard-coded in `sp` throughout (10, 11, 12, 13, 14, 15, 16, 17, 18, 20, 21, 22, 27, 48, 58) and do not use `MaterialTheme.typography`. | every screen file | both | P3 | deferred: moving to a type scale is a redesign, out of scope for a bug fix |
| UI-26 | History and Health chart axes, large font | Y-axis labels are 10 sp in a fixed 44 dp column. A long value such as `-1,250` can be clipped, and labels are aligned to the top or bottom rather than centred on grid lines. | `Charts.kt:107-114` (tick format), `:210-216` (History), `:324-328` (Capacity), `:365-390` (`AxisBesidePlot`); base was a fixed 44 dp column with `Arrangement.SpaceBetween` inside the plot's height | both; 360 dp, 200% font, Current chart with −1200 and −900 mA samples | P2 | fixed. At 200% the lower tick `-1250` needs 50.49 dp (API 34 Roboto, 20 rendered dp) against 38 dp offered. The axis column takes the width of its longest tick (minimum 44 dp). A review then found that the end labels were still placed inside the plot height, half a line box off their grid lines at 0 and full height. `AxisBesidePlot` now centres each of the three labels on the grid line (0, half, full plot height) and reserves half a label height above and below. Hosted `p07` (Current chart) and `p15` (Capacity chart, fixture with two charges of 3800 and 3750 mAh) assert each label's centre is within 3 px of its grid line, and `p07` that the signed ticks are whole. |
| UI-27 | Overview hero panel | The "● LIVE" badge is untranslated, the bullet is read aloud as "black circle", and it is shown while data is only refreshed every 15 s with the app open. | `values/strings.xml` `live_badge`, `OverviewScreen.kt` | both | P3 | deferred: wording of the badge is a product decision |
| UI-28 | Overview, Time to full when charged | "TIME TO FULL" shows "0 h 0 min" for a full battery that is plugged in. | `OverviewScreen.kt` `forecastMinutes` | both | P3 | deferred: copy decision (would repeat "Charged" from the line above) |
| UI-29 | Widget vs app wording | The widget says "Discharging", while the app's Overview says "On battery" for the same state. | `BatteryWidget.kt` `stateRes`, `Formatters.chargeState` | both | P3 | deferred: wording decision; widget text is tested as-is |
| UI-30 | Selected tab, dialogs and scroll after app process death | These states are not fully restored after Android kills the process. | `app/src/main/java/dev/voltra/ui/VoltraViewModel.kt` `VoltraUiState` | both, all forms | P3 | deferred. Voltra currently opens on Overview after process death. Recreating or rotating an open activity keeps the view model, the tab and the exact pixel scroll offset; the hosted run `p10`–`p14` is planned to assert it (see Rendered verification); process death is not covered. |
| UI-31 | Charts with TalkBack | A chart announces range and latest value only; individual points cannot be explored without touch dragging. | `Charts.kt` semantics | both | P3 | deferred: needs a custom accessibility action design |
| UI-32 | Navigation bar at 200 % font in Russian | Four items with long labels ("Настройки") may be cut or wrap on a 360 dp phone. | `VoltraApp.kt` | both, ru; unconfirmed | P3 | deferred: Material component behaviour, needs a render to judge |
| UI-33 | Overview, matching recent session but live level unavailable | An unavailable level was shown as `−1%` in the arrow range even though the gauge displayed a dash. | `app/src/main/java/dev/voltra/BatteryData.kt` missing live level, `app/src/main/java/dev/voltra/ui/screens/OverviewScreen.kt` current-session card | both, all forms | P2 | fixed. Endpoints are formatted independently as measured percentages or dashes. `OverviewLevelRangeTest` covers valid and unavailable endpoints. |
| UI-34 | History, selected temperature point | Light-theme orange value text on the readout panel was 3.33:1, below 4.5:1. | `app/src/main/java/dev/voltra/ui/components/Charts.kt` readout and `app/src/main/java/dev/voltra/ui/theme/Theme.kt`; #C85D16 on #DFE8DF | light; all forms | P3 | fixed. Readout text uses theme text colours, and the plotted series stays orange. `ThemeContrastTest` covers both foregrounds on the actual readout panel in both themes. |
| UI-35 | History and Health section headings (`SectionTitle`), Russian, 360 dp, 200% font | The subtitle took its preferred width and both texts were single-line, so `Скорость` (153 dp) next to `По сохранённым сессиям` (293 dp) in 320 dp kept about 19 dp and was ellipsized. | Base `CommonComponents.kt:61-89` (`SectionTitle`; both texts `maxLines = 1` at `:76` and `:85`, trailing `Spacer` at `:80`); used at `HistoryScreen.kt:67-72`, `:155-158`; fixed in `CommonComponents.kt:82-136` | both, ru and large font | P2 | fixed. Both texts sit on one line only when they fit whole; otherwise the caption moves under the heading and each wraps instead of truncating. Hosted check `p06` measures both lines against the API 34 Roboto width. |
| UI-36 | Health, "Details · Estimate" card | `estimates.capacityMah` was labelled "Measured" with the hint "Capacity", although it is computed from qualifying charging sessions, while the panel above calls the same data an estimate. | `HealthScreen.kt:133-139` (now `:135`, `:137`); `BatteryData.kt:318-329`, `History.kt:142-157`; strings `metric_capacity_estimate`, `metric_capacity_hint` in both languages | both, en/ru | P2 | fixed: "Estimated capacity" / "Оценка ёмкости", hint "From charging sessions" / "По зарядкам". Known (3888 mAh) and unavailable (—) cases are checked on hosted frames `p08`/`p09` against the texts of the one card (value, hint, no "Measured"); `StringResourcesTest` guards the wording. See UI-39 for the hint wrapping. |
| UI-37 | Widget picker, 110×72 to 180×110 dp, en/ru | `125007f:app/src/main/res/layout/battery_widget_preview.xml:15-18` inherited `maxLines=1` from `widget_styles.xml` (`Widget.Voltra.Text`, `:17-22`), so at 180×110 the detail read `Temp …` / `Температ…` and the health estimate was invisible. `b114ccf` (`:15-25`) gave it the leftover height with up to three lines and the last line was sliced at 128×82 and 145×91 dp (a 42 dp layout showing 34 dp). `a6bca54` (`:15-21`, `WidgetViewsTest.kt:124-131`) made it one line, but at 110×72 dp the Russian line `Здоровье ~94% · 14:30` has 86 dp, so the estimate itself ended in an ellipsis (`Здоровье ~9…`) in both themes and the test only required it from 145 dp wide. | now `layout/battery_widget_preview.xml:15-29` (one line, `autoSizeTextType=uniform` 12 dp down to 9 dp); `values/strings.xml:288`, `values-ru/strings.xml:278` (`widget_preview_detail`); `WidgetViewsTest.kt:120-135` (`assertPickerDetail`) | dark card; en/ru | P2 | fixed: the picker detail is one line that shrinks until the whole estimate fits, so no line is sliced at any card height and no digit is cut; only the time after the estimate may end in an ellipsis. `WidgetViewsTest` (APIs 30 and 34, en/ru, light/dark, 100/150/200% font) asserts one line inside the card at 110×72, 128×82, 145×91, 162×101 and 180×110 and the whole localized estimate at every one of those sizes, at least 9 dp text. Not rendered on a launcher or checked on a device since this change; the widget frames of `renderChangedScreens` (`widget-picker-*`) are planned |
| UI-38 | Hosted capture harness: first read | A read started by the view model's constructor does not set `isRefreshing`, so a fixture could be replaced after installation. `cbd104e:app/src/androidTest/java/dev/voltra/UiAuditScreenshotTest.kt:179` assigned `loadFailed` and cleared the snapshot directly, and `:397-411` waited 750 ms; `a6bca54` (`:189-205`) replaced the source and cleared the state after the activity had started and then called `refresh()` by hand, so the constructor's own first read (which used the default source) was never the failing one. The file did not exist at base. | now `VoltraViewModel.kt:76-83` (`snapshotSource`), `:104` (the constructor's read through `startupSource`), `:200-202` (`refresh`, `refreshFrom`) and the companion `startupSource` and `laterSource` (`:453-466`); `UiAuditScreenshotTest.kt:157-232` (`exerciseChangedPaths`, first read and Retry), `:464-500` (`startupFailureNeedsTheConstructorRead`), `:926-955` (`applyFixture`, `settleStaleRead`) | n/a (test source) | P3 | fixed: `VoltraViewModel.startupSource` is used only by the one read the constructor starts, and `laterSource` by every other read (the activity's refresh on resume, Retry); both are set before the activity (and so the view model) exists. The constructor's read fails at once; every later read is held until the test releases it, so the `loadFailed` that the test waits for, without assigning or clearing any state, can only have come from the constructor's read (it also asserts that read ran exactly once and that the later reads were still held). The control `startupFailureNeedsTheConstructorRead` holds the constructor's read like the others: for three seconds no failure may appear, and only releasing them produces it, so a constructor that skipped its read would fail the check above. Then the Retry button is tapped while the read still fails (the failure stays and the read count rises), and again after the source succeeds (the fixture snapshot is installed). Installing a fixture still starts one controlled successful and one controlled failing read before the revision changes, releases each, waits for its completion and then asserts the snapshot is the same instance and no failure was reported. `refresh` does not revision-gate a failure, but a failure only sets `loadFailed` while no snapshot is loaded, so it cannot blank a loaded fixture. Planned frames `p00`, `p01`; the control logs `OK (1 test)` |
| UI-39 | Health, "Estimated capacity" card at 360 dp, 200% font, English | The new hint "From charging sessions" needs three lines in the 122 dp the card offers. `cbd104e:app/src/main/java/dev/voltra/ui/components/CommonComponents.kt:138-175` (`MetricCard`, `maxLines = 2` at `:157` and `:170`) ellipsized the third. At base (`3421fa4:…/CommonComponents.kt:92-129`, `MetricCard`, one line each at `:110`, `:118`, `:125`) the old one-word hint "Capacity" fitted; the longer hint is what exposed it. | now `CommonComponents.kt:139-173` (`MetricCard`, no line limit) and `:175-` (`MetricRow`); `HealthScreen.kt:135-139` | both, en and ru, large font | P2 | fixed: title, value and hint wrap and `MetricRow` keeps the cards equal in height. Planned frames `p08`/`p09` read the whole hint from the card and, when it is a separate node, check it is not cut |
| UI-40 | Home-screen widget with two launcher configurations | A widget instance that has a compact configuration (80 dp) and a larger one (180×110) was drawn from `OPTION_APPWIDGET_MIN_HEIGHT` alone, so the larger configuration lost temperature and the health estimate. At base (`3421fa4:app/src/main/java/dev/voltra/BatteryWidget.kt:47-81`, `update`) one view with the full detail went to every size; the height-dependent detail came with the first widget fix, and `cbd104e:…/BatteryWidget.kt:28`, `:117-130` (`widgetHeight`, `update`) sent one view per minimum height. | now `BatteryWidget.kt:117-178` (`widgetHeight`, `hostSizes`, `viewsBySize`, `viewsFor`, `update`) | dark card; Android 12+ hosts | P2 | fixed: on Android 12 and later one view per reported size is sent as a responsive `RemoteViews`; older hosts keep the minimum-height view, which fits every configuration. `WidgetViewsTest.kt:174-200` builds the 180×110 and 260×80 views (the larger keeps `Temp 31.4 °C` and `Health ~94%`, the compact one does not), requires `viewsFor` to submit a responsive object (larger than the single-view fallback) and keeps the fallback test (`:203-209`). The host view test `exerciseHostedWidget` (`UiAuditScreenshotTest.kt:510-689`) binds the widget to a real `AppWidgetHostView`, makes the host report 180×110 and 260×80 dp as the provider's own sizes (the host subtracts its default padding, so the test measures that and adds it back, then asserts the exact sizes), sizes the host view so the card is that size, and judges the laid-out detail line (whole text, line count, no ellipsis, not cut by the card); planned frames `h00`–`h03`, see Rendered verification |

## Other checks and scope

- **Targets and insets, by inspection.** Material controls and the existing inset modifiers remain
  in place. The hosted captures use the activity and its production scaffold. Launcher-specific
  widget insets are not covered; rotation and recreation of an open activity are covered only as described under Rendered verification.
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
emulator, and did not exercise Compose, real launcher insets or live resizing. It predates the
one-line picker of UI-37, so its picker frames no longer describe the shipped layout; only the live
widget level and detail results carry over (the live layout is unchanged except for UI-40).

The Android workflow runs the required Gradle tasks and the release APK signature check. On pull
requests it also runs `.github/scripts/render-ui-audit.sh` on a hosted API 34 emulator and uploads
the `voltra-ui-audit` artifact. Treat capture output as pending until the matching run completes,
and inspect the actual PNGs, not just the workflow status. Instrumentation logs accompany the frames.
Earlier runs on this branch produced no PNG: the artifact held only `emulator.log` and `logcat.txt`,
because the emulator could not find its AVD. The script now creates the AVD in a directory it pins for
both the creating tool and the emulator, proves that directory holds the AVD and that the emulator lists
it, creates the upload directory and the exit handler first, and spends one 600-second boot budget across
all attempts. On a failure it also writes `avd.txt` next to the logs. The boot wait (`.github/scripts/wait-for-boot.sh`) caps every `adb` probe by the time left and rejects a boot reported after the deadline; `.github/scripts/test-wait-for-boot.sh` runs it out of process against a fake `adb` (a prompt reply, a reply later than the whole budget, a boot reply after the budget, a dead emulator), and the Android workflow runs it before the render step. The first-read control `startupFailureNeedsTheConstructorRead` runs once before the path profiles.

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
system dark at 200% (twelve profiles, 16 frames each, enforced by the script). Input is real touches
and the system Back action; battery reads go through the view model's own refresh with controlled
results. Controls are located by where their text is, so the test does not depend on one accessibility
node carrying both text and state. Each run asserts the system night mode and that the window
background follows the app theme. The first read is made to fail before the activity exists, so the
`p00` frame shows the failure state under the system theme (the in-app theme is only applied to the
fixture that follows).

| Frames | State and assertion |
| --- | --- |
| p00–p01 | The view model's own first read fails (`p00`); "Try again" while the read still fails keeps the failure; "Try again" after it succeeds installs the snapshot (`p01`) |
| p02 | Settings, then system Back returns to Overview without leaving the app |
| (no frame) | Settings is left at its bottom, Health is visited, and the same clear row is at the same place on return; the six Settings group titles are accessibility headings |
| p03–p04 | Switch row, found from the top: one checkable node at least 60% of the scroll width that toggles from a touch on its title (restored afterwards) |
| p05 | Export and clear buttons, as clickable nodes holding their labels, with equal heights |
| p06 | History heading and caption whole at the visible scroll position |
| p07 | Current chart with −1200/−900 mA: high and low ticks whole, and all three ticks within 3 px of the grid lines |
| p08–p09 | Health "Estimated capacity" card with a known value and with the unavailable dash, each with its hint and without "Measured" |
| p10–p11 | The History & Data title is the named anchor, scrolled into view away from the top; the activity is recreated at the same size; before any scroll the anchor is on the same tab and within 2 px of where it was |
| p12–p14 | Portrait scrolled a short way (`p12`), rotated to landscape (`p13`) and back (`p14`); the scroll offset is measured before any gesture after each rotation, see the coverage note below |
| p15 | Health capacity chart (two charges: 3800 and 3750 mAh) with its three ticks within 3 px of the grid lines |

Matrix 3, `UiAuditScreenshotTest#exerciseHostedWidget`: 360×800, en/ru, light/dark system theme, 100% and
200% font (eight profiles, 4 frames each, enforced by the script). The script grants the app the bind
permission (`cmd appwidget grantbind`); the test binds the real `BatteryWidget` to a real
`AppWidgetHostView`, reports two configurations of the one instance through the host's size API (180×110 and
260×80 dp), and each poll submits the fixture through the production `BatteryWidget.update`. A host view
deducts its default padding (8 dp per edge on API 34) from every size it reports, so the test asks once,
reads back what the provider received, adds the difference, and asserts that the provider now gets exactly
180×110 and 260×80 dp; it then makes the host view larger by that padding and asserts that the rendered card
is 180×110 or 260×80 dp. At 180×110 the laid-out detail must be the whole line (state, time, temperature,
health estimate; at most three lines, no ellipsis, not cut by the card), at 260×80 exactly the compact line
without them, each after the first layout, after resizing between the two, after rotating the device to
landscape and after rotating back (the view is re-attached to the new activity each time). The light and dark
themes are separate profiles, so every one of the four frames exists in both.

| Frames | State |
| --- | --- |
| h00–h03 | Host at 180×110 (full detail); resized to 260×80 (compact); landscape; back in portrait |

Every fixture installation first proves that reads begun earlier cannot replace it (UI-38). Cut-label
checks compare a node's width with the API 34 Roboto advance width of its text at the rendered size;
wrapped text counts as whole. Chart ticks, headings and buttons are checked this way, by height, or by
position against the plot.

Recreation and rotation coverage, as actually asserted. The same-size recreation (`p10`–`p11`) checks the
named anchor: Compose restores a scroll as a pixel offset, so with an unchanged layout the History & Data
title must sit where it did within 2 px, and a reset to the top or any other offset fails it. The rotation
check (`p12`–`p14`) measures the pixel offset itself, before the first gesture after each rotation: every
text that is on screen both at the top of the page (taken in that orientation) and now has moved up by the
same number of pixels, at least two such texts must be shared, and they must all agree. Settings is scrolled
a short way in portrait (the test requires 40 to 220 px, so that top-of-page texts stay on screen in the
landscape layout), rotated to landscape and rotated back with no gesture, and the offset must be the same
within 2 px in both orientations; a reset to the top, or a jump to another nonzero offset, fails. The
tolerance helper is itself asserted to reject an offset of zero, three pixels more and twice the offset.
This holds for a short scroll that is smaller than the landscape page; a scroll beyond the shorter
landscape range would be clamped, which the test does not cover. Anchor-preserving restoration across a
rotation by section rather than by pixel offset would need a product change and is deferred. Rotation with
the activity's own refresh loop running is not covered: the loop is stopped for the run.

### Remaining checks

- Not run: TalkBack on the Settings switches, sliders and headings; launcher-specific widget insets and
  a real launcher (the host check above uses the platform's `AppWidgetHostView` in the app's own window, not a
  launcher); mismatched-theme system starting frames (UI-12); dialogs, notifications and process-death
  restoration. The headless widget measurements do not stand in for launcher or Compose frames.
- No Android CI run, Gradle task or emulator has run on the head that carries these fixes at the time this
  is written; everything marked planned above is unproven until that run's job and artifact are read.
  Frames actually produced so far: none. The only run that reached the hosted step failed on a Maven Central
  HTTP 429 during test dependency resolution, so it ran no unit test and uploaded no frame. The boot-wait
  test and the unit tests listed above have not run on a CI runner either (the boot-wait test was run once
  locally against a fake `adb`, with the late-reply cases failing on the previous wait).
- The documented deferrals are UI-12 (system splash only), UI-24 (date/time consistency), UI-25 (type
  scale), UI-27 (live badge), UI-28 (full-battery forecast wording), UI-29 (state wording), UI-30
  (process-death restoration), UI-31 (non-touch chart navigation) and UI-32 (Russian navigation labels
  at maximum font), plus anchor-preserving scroll restoration across a rotation (see above). All are P3; the
  reasons are in the table.
