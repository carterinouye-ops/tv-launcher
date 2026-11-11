# Liquid Glass reference for Malino Glass

Research notes (2026-11-05) on Apple's Liquid Glass, and how the GL renderer
(`gl/GlassRenderer.kt`, main glass fragment ~L2884–3360) compares.

Apple publishes **no numbers or shader math**. Everything below is either a
behavior Apple states (quoted from the WWDC25 sessions) or a community
reconstruction (marked as such).

## 1. What Apple says the material does

Sources: WWDC25 219 "Meet Liquid Glass", 356 "Get to know the new design system".

### Optics
- **Lensing is the identity.** "Bends, shapes, and concentrates light in real time"
  rather than scattering it (old blur materials scattered). Blur/frost is secondary.
- **Thickness scales with size.** When glass grows (menu from a button, sidebar) it
  simulates "a thicker, more substantial material": *deeper, richer shadows*,
  *more pronounced lensing and refraction*, *a softer scattering of light*.
  Small controls stay thin.
- **Specular highlights come from lights in an environment** and "respond to
  geometry". On system events (lock/unlock) "these lights move in space, causing
  light to travel around the material, defining its silhouette". Sometimes driven
  by device motion.

### Adaptivity
- Each layer (shadow, tint amount, dynamic range) "continuously adapts based on
  what's behind it".
- **Small elements** (nav bars, tab bars) **flip light↔dark** with the background.
  Glyphs on them flip too, mirroring the glass.
- **Large elements** (menus, sidebars) adapt but **do not flip** ("too distracting").
  Instead, "light from colorful content nearby can subtly spill onto its surface"
  and into its shadow.
- **Shadow opacity is background-aware**: stronger over text/busy content, weaker
  over a plain light background.

### Motion
- **Materialize, don't fade**: "objects materialize in and out by gradually
  modulating the light bending and lensing". Not an alpha fade.
- **Interaction**: "instantly flexing and energizing with light", gel-like.
  "The material illuminates from within… starting right under your fingertips,
  the glow spreads throughout the element and onto any Liquid Glass elements nearby."
- **Morphing**: one floating plane; controls "continually shape shift" between
  states; menus "pop open" in place from their source; sheets spring from their
  source element.
- **Focus loss** (Mac/iPad windows): the glass "visually recedes".

### Variants and layering
- **Regular**: adaptive, works anywhere. **Clear**: no adaptivity, more
  transparent, *needs a dimming layer* for legibility, and only over media with
  bold, bright content on top. Never mix the two.
- Glass is for the **navigation layer only**. "Always avoid glass on glass."
  Content on glass uses fills, vibrancy and transparency, not more glass.
- Tint: "a range of tones mapped to content brightness underneath", like
  real coloured glass. Only for primary actions. Never an opaque fill.

### Shape (356)
- Fixed radius, **capsule** (radius = height / 2), or **concentric**
  (inner radius = outer radius − padding). Avoid "pinched or flared" corners.

### Accessibility
- Reduce Transparency → frostier. Increase Contrast → mostly black/white with a
  contrasting border. Reduce Motion → weaker effects, no elasticity.

### tvOS 26 specifics
- Only the 2nd-gen Apple TV 4K and later get the material, so it's GPU-gated
  like ours on the Mali-G52.
- Used for navigation, Control Center, playback controls, and app icons with
  "depth and specular highlights" (the home screen "sparkles at the edges").
  The program stays primary, and the glass keeps video "front and centre".
- Apple's HIG pages render client-side and couldn't be fetched. Focus-state details
  (lift, parallax specular) still need checking in a browser.

## 2. Community shader recipes (reconstructions, not Apple's)

- **Shape**: rounded-rect SDF (Inigo Quilez); gradient = refraction direction.
  No public recreation uses a true superellipse (QWEA0 lists it as "not done").
- **Bezel profile**: displacement only in an edge band, flat centre.
  Zenn: `curve = pow(1 - clamp(-d/edge,0,1), 1.6)`, `disp = grad*curve*k*edge*0.9`.
  QWEA0: inverse-power falloff `(1 + x/k)^-p`, k = bevel/4.
- **Dispersion**: R and B offset either side along the normal, edge-only.
  QWEA0 says it reads as rainbow above ~0.25 strength.
- **Specular**: QWEA0 measured iOS 26 Control Center: **two symmetric lobes**
  at 30° and 210° (pow ≈ 4.5) on a ~2 px edge line, plus a ≤ 6 px glow on the lit side.
- **Vibrancy**: ~1.4× saturation, boosting low-saturation colours more.

## 3. Gap analysis vs. our renderer

Already matching: SDF shapes with analytic normals; cubic smooth-min liquid union
(`liquidUnion`); refraction concentrated in a shoulder band with a clear face;
edge-only dispersion; environment-sampled reflections (`GlassEnvironment`);
highlight compression over bright backdrops (`clearContrastGain`); one floating
plane that morphs (pill → player, clock pour).

Gaps, roughly in order of visual payoff:

1. **Panels fade with alpha.** `fragColor = vec4(…, cover * uPanelVisibility)`
   (from `panel.opacity`). Apple's materialize ramps lensing, reflections and
   frost up from zero, with only a short alpha tail. Proposal: also scale
   `lensPower`, `reflection` and `frost` by a `materialize` factor.
2. **Thickness doesn't scale with size.** `lensPower` is capped around 18–26 px
   whatever the panel size ("one optical recipe"). Per Apple, the large player,
   browser sheet and expanded widget should get deeper lensing, a softer frost
   and a deeper shadow than the nav pill. Proposal: one `thickness` term from
   `min(halfSize)` that feeds `lensPower`, `opticalRadius`, `frost` and the shadow.
3. **Static light.** Fixed direction `(-0.65,-0.76)` with a single lobe, and the
   opposite edge is *darkened* (`opposingLight`). Apple's highlights travel around
   the silhouette on events, and the measured iOS look has a weaker second lobe
   on the opposite corner. Proposals: (a) a dim secondary lobe at ~180°;
   (b) a `uLightAngle` uniform swept around the silhouette on wake / HOME press /
   player open (~600 ms).
4. **No focus "energize".** There's no counterpart to the press glow. On TV, the
   equivalent is a D-pad focus change: brief inner illumination entering from the
   side the press came from, spreading across the element and faintly onto
   neighbouring glass, plus a small gel overshoot. The squish uniforms
   (`uHomeSquish`, `uPausedSquish`) and `LiquidMotion` would carry it.
5. **Adaptivity is one-sided.** Only bright highlights are compressed. Missing
   pieces: shadow opacity that rises over busy/dark backdrops, and light↔dark
   flipping of small glass (nav pill) and its glyphs over very bright or very
   dark wallpapers. Large glass shouldn't flip; it should take colour spill
   from nearby content (`uEnvironment` already holds the data).
6. **Concentricity audit.** Check that dock tiles, the selector inside the nav
   pill, and the player card's inner art use `outer radius − padding`.
7. **Accessibility.** Map Fire TV's high-contrast text setting to a frostier,
   bordered variant.

Perf notes: items 1, 3 and 5 are uniform/ALU-only (no new texture reads). Item 2's
softer scatter can reuse `uBlur`. Item 4 only runs during transitions. All of them
should fit the Mali budget in `memory`: swipe 11 ms, sheet 4.1 ms.
