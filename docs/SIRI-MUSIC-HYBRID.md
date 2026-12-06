# Music ribbon material

The music effect combines audio-reactive ribbon surfaces with an independently moving artwork-color field. The reference is broad translucent fabric, a bright colored lip, and soft surrounding bloom. The glass defines the available volume; ribbon paths do not trace its perimeter.

## Rendering

`GlassRenderer` updates four color anchors once per frame on the GL thread. Each anchor contains a normalized position, artwork-palette blend, and influence radius. The shader samples their smooth weighted field separately from the ribbon motion.

Two low-frequency interpolated noise fields gently deform three ribbon surfaces. The approved compact pill retains its travelling curves and light treatment. The expanded player now uses a wider horizontal bundle of independently phased, open waves with tapered ends. Its measured control-section bounds position the wave behind the buttons, above the artwork. As the player opens, the rendering bounds interpolate from the pill to this control area without restarting time or either audio envelope. Expanded sheets fill the span between an independently moving crest and a quiet central waist, giving them broad translucent surfaces instead of thin line-shaped bodies. A localized brighter colored lip, mid-width bloom, and diffuse halo surround those surfaces. Overlapping sheets naturally concentrate light. Local absorption and hue-preserving brightness compression maintain album colors over bright wallpaper.

The shared clock optical depth sets a horizontal endpoint inset so the structure tapers before the strong bevel. The glow has no flat-face mask and can fall off naturally around the floating wave. Expanded rays receive no displacement on the flat face; glow reaching the optical shoulder receives up to 6% of wallpaper displacement. The approved compact material retains 32%. Wallpaper and glass geometry retain their existing optics.

The expanded material uses the existing reduced-resolution wave texture. The compact pill evaluates the same material in its existing glass pass. Color-anchor trigonometry is computed once per frame rather than per fragment. There are no new full-screen blur or particle passes.

## Audio

The existing output-mix FFT driver supplies bass (60–250 Hz), midrange (300–3400 Hz), and smoothed positive changes above their recent levels. Bass expands folds and broad glow; midrange bends and separates sheets; transients brighten their lips. The midrange is not isolated vocals. Audio changes geometry/light intensity without resetting either animation clock. Artwork colors continue to come from the existing Palette extraction.

## References

- [Apple: new Siri AI, WWDC26](https://developer.apple.com/videos/play/wwdc2026/121/?time=7). The isolated floating wave around 0:07 supplies the visual reference for tapered, overlapping surfaces. This is an original approximation, not Apple's production shader.
- [Research and implementation comparison: Aurora](https://github.com/tornikegomareli/Aurora). Independent recreation; the production Apple shader is not incorporated. Its separation of moving color, smooth deformation and multiple glow widths informed the design. This shader uses its own implementation.
- [Liquid-glass wave recreation](https://github.com/neeldedkawala/ios-siri-animation). Existing project attribution is retained in `app/src/main/assets/licenses/siri-wave-reference.txt`.
- [Apple: custom visual effects](https://developer.apple.com/videos/play/wwdc2024/10151/). General gradient and shader guidance, not Siri's production implementation.

## Validation

`MusicMaterialCheck` renders the production shader on the TV's actual GLES driver. It checks that color can move while geometry remains fixed, geometry flows independently, bass and midrange deform the material, warm/cool artwork hues survive, compact ribbons retain visible height, and zero amount clears the effect. It exports representative material images in its report. `GlassEfficiencyCheck` additionally verifies cached and uncached rendering across the existing player poses.
