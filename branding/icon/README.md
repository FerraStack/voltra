# Voltra launcher icon: Ember Glow

A charge-ring gauge (an open ring, gap at the bottom) with a lightning bolt inside it, in a
light-to-lime gradient (`#F6FFA8` to `#B8F03C`) on a deep olive tile (`#1F2D0B` to `#0C1304`,
with a soft `#B8F03C` glow at the upper left). Adaptive icon, 108 dp canvas, artwork inside the
66 dp safe circle.

| File | What it is |
| --- | --- |
| `icon.svg` | Background and foreground composed (108 x 108). |
| `ic_launcher_background.svg`, `ic_launcher_foreground.svg`, `ic_launcher_monochrome.svg` | The three adaptive-icon layers. Masters for the VectorDrawables. |
| `icon-512.png` | The 72 dp visible window, full-bleed at 512 px (store/listing icon). |
| `preview.png` | Circle, squircle and rounded-square masks, plus 48 px light/dark/themed checks. |

## Provenance

The SVG layers, `icon.svg` and `icon-512.png` are taken unchanged from the approved
Ember Glow logo proposal (December 2026, direction 2, Voltra mark). They are not
generated in this repository. `preview.png` is the proposal's mask preview stacked over its
48 px legibility preview (enlarged 2x with nearest-neighbour sampling, centred on the mask
preview's ground colour). Replace the files by copying new proposal output over them.

## Android resources

`app/src/main/res/drawable/ic_launcher_{background,foreground,monochrome}.xml`
are generated from the three layer SVGs (108 x 108 dp viewport, gradients as
`aapt:attr` gradients). `mipmap-anydpi-v26/ic_launcher.xml` and `ic_launcher_round.xml` wire
them as adaptive icon plus monochrome (themed icon) layer. minSdk is 24, so
`mipmap-anydpi/ic_launcher.xml` and `ic_launcher_round.xml` (API 24 and 25, no adaptive icons)
hold the same art as one 48 dp VectorDrawable each: the 72 dp visible window of the background and
foreground layers (a group translated by -18 dp) with the background cut to a rounded square or a
circle. They are derived from the layers by hand, so when a layer changes, change them too:
`verify.sh` does not read them.

```
branding/icon/tools/build.sh    # SVG layers and notification icon -> VectorDrawables (python3)
branding/icon/tools/verify.sh   # (no arguments) VectorDrawables -> SVG -> PNG, compared with icon-512.png
```

`tools/svg2vd.py` converts the layers (it accepts only what they use: `<path>` and
`<rect>`, solid or gradient fills and strokes, `stop-opacity`) and refuses anything else:
an unsupported element or attribute (`opacity`, `fill-opacity`, `transform`, `style`, ...)
is an error rather than being dropped, and so is a stroke width of zero or less.
`tools/vd2svg.py` is its independent inverse, so `verify.sh` renders the shipped
VectorDrawables rather than the masters: it rasterises background plus foreground over
the 72 dp window at 512 px with `rsvg-convert`, compares the result with `icon-512.png`
with ImageMagick (limit: RMSE 1 % of full scale, currently about 0.1 %, at most 2 of
255 on any channel from 8-bit alpha rounding) and checks that the monochrome layer has the
same alpha silhouette as the foreground. `vd2svg.py` renders `fillAlpha`, `strokeAlpha`,
`fillType`, stroke width, cap and join, and solid or linear/radial gradient paints. It
decodes all four Android colour literals (`#RGB`, `#ARGB`, `#RRGGBB`, `#AARRGGBB`) and
rejects any other form. Anything it does not render is an error rather than ignored: any
attribute on `<vector>` other than the size and viewport (so `alpha`, `tint`, `tintMode`,
`autoMirrored`, ...), any element other than `<path>`, and any path or gradient attribute
outside the list above (`tools:` design-time attributes are allowed). It also rejects what
Android itself cannot draw or inflate, so the SVG render never stands in for a different
result: a painted stroke whose `strokeWidth` is zero or omitted (Android draws a hairline,
SVG draws nothing), a radial gradient with a radius of zero or less, a gradient with fewer
than two `<item>` stops, and an `<item>` that has child elements. `verify.sh` takes no
arguments (the limit is fixed at RMSE 0.01) and fails when the reference is missing or
unreadable or the comparison gives no numeric result.

```
python3 -I branding/icon/tools/test_verify.py   # probes: hostile variants must be rejected
```

## Notification icon

`ic_stat_voltra.svg` is the monochrome layer in white on a transparent 24 x 24 canvas, and
`build.sh` turns it into `app/src/main/res/drawable/ic_stat_voltra.xml` (24 dp). It is not new
art: every coordinate, radius and stroke width is the monochrome layer's, scaled by 0.37 and
centred on the mark's painted bounds, so the ring is 22 dp wide with 1 dp of margin at each side.
Nothing is thickened: the ring stroke comes out at 3.5 dp (2.3 px at 16 dp on a 1x screen) and the
bolt stays clear of the ring. `test_verify.py` holds the two files to that transform; change the
monochrome layer and this file together. `verify.sh` does not read it.

The alert icons `ic_stat_low_battery.xml` and `ic_stat_temp.xml` are not derived from the mark:
they are solid white symbols that say what the alert is about.

## Home-screen widget colours

The widget card (`app/src/main/res/values/colors.xml`) uses the tile's colours in both system
themes. Contrast on the card colour `#1F2D0B`:

| Colour | Use | Contrast |
| --- | --- | ---: |
| `#B8F03C` (tile lime) | wordmark | 10.82:1 |
| `#F6FFA8` (light end of the mark's gradient) | battery level | 13.76:1 |
| `#ABB671` (65 % of `#F6FFA8` over `#1F2D0B`) | detail line | 6.72:1 |
| `#3B5014` (18 % of `#B8F03C` over `#1F2D0B`) | card outline, decorative | 1.63:1 |

`WidgetContrastTest` holds the three text colours to 4.5:1 or better.
