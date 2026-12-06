package com.carter.glasslauncher.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.opengl.GLSurfaceView
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.load
import coil.dispose
import coil.request.Disposable
import coil.request.ImageRequest
import com.carter.glasslauncher.data.*
import com.carter.glasslauncher.gl.BrowseGlassFrame
import com.carter.glasslauncher.gl.BrowseMotion
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.view.AppFocusDrawable
import com.carter.glasslauncher.util.applyTileLiftShadow
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.abs

/** A rounded streaming sheet below the home dock, sharing its glass material. */
class StreamingBrowserController(
    private val root: FrameLayout, private val dock: View, private val nav: View,
    private val clock: View, private val surface: GLSurfaceView, private val renderer: GlassRenderer,
    private val scope: CoroutineScope, private val prepare: () -> Unit,
    private val returnToDock: () -> Unit, private val openApp: (Intent) -> Unit,
    /** The clock's own resting offset (it lifts to make room for the continue card). */
    private val clockRest: () -> Float = { 0f },
    /** Anything else riding on home, told how far home has lifted. */
    private val onLift: (Float) -> Unit = {}
) {
    private val context = root.context
    private val density = context.resources.displayMetrics.density
    private fun dp(n: Int) = (n * density + .5f).toInt()
    private val catalog = StreamingCatalogRepository(context)
    private val images = ImageLoader.Builder(context)
        .memoryCache { MemoryCache.Builder(context).maxSizeBytes(8 * 1024 * 1024).build() }
        .diskCache { DiskCache.Builder().directory(File(context.cacheDir, "browse-images")).maxSizeBytes(24L * 1024 * 1024).build() }
        .crossfade(false).build()
    private val overlay = FrameLayout(context).apply {
        visibility = View.GONE; isFocusable = true; clipChildren = false
    }
    private val sidebar = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(14), dp(10), dp(12))
        // The renderer supplies one frosted glass lens behind these unboxed rows.
        clipChildren = false
    }
    private val serviceList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
    private val content = object : RecyclerView(context) {
        override fun requestChildFocus(child: View, focused: View?) {
            super.requestChildFocus(child, focused)
            // RecyclerView normally reveals only the small focused button. Restore the
            // entire first section when focus returns to any top-card control instead.
            if (getChildAdapterPosition(child) == 0) post {
                if (child.hasFocus()) restoreHeroPosition()
            }
        }
    }.apply {
        layoutManager = LinearLayoutManager(context).apply { initialPrefetchItemCount = 1 }
        // Clip the page viewport, while letting each row's artwork shadow fade
        // beyond the row itself instead of ending at a rectangular item boundary.
        clipToPadding = true; clipChildren = false; setPadding(dp(5), dp(4), dp(5), dp(8))
        itemAnimator = null; setItemViewCacheSize(2)
        recycledViewPool.setMaxRecycledViews(0, 1); recycledViewPool.setMaxRecycledViews(1, 3)
    }
    // Every title row draws from one pool, so swapping a row's titles rebinds tiles
    // instead of building new ones (each build is ~10ms of UI thread on this TV).
    private val tilePool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(TILE_PORTRAIT, 12); setMaxRecycledViews(TILE_WIDE, 10)
    }
    private val sections = Sections()
    private var services = emptyList<StreamingService>()
    private val serviceButtons = mutableListOf<View>()
    private var selectedProvider = 0
    private var pendingContentFocus = false
    private var page: CatalogPage? = null
    private var message = "Loading your services…"
    private var loadJob: Job? = null
    private var selectionJob: Job? = null
    private var detailsJob: Job? = null
    private var detailsDialog: AlertDialog? = null
    private var attachedHero: Hero? = null
    private var heroRotationScheduled = false
    private val heroVisibleRect = android.graphics.Rect()
    private val heroRotation = Runnable {
        heroRotationScheduled = false
        if (canRotateHero()) attachedHero?.advance(1)
        updateHeroRotation()
    }
    private val heroPreDraw = android.view.ViewTreeObserver.OnPreDrawListener { updateHeroRotation(); true }
    private val heroWindowFocus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { updateHeroRotation() }

    private fun canRotateHero(): Boolean {
        val hero = attachedHero ?: return false
        return isActive && !closing && !paused && progress >= .999f && hero.canAdvance && !hero.isMoving &&
            root.hasWindowFocus() && detailsJob?.isActive != true && detailsDialog?.isShowing != true &&
            (!content.hasFocus() || hero.frame.hasFocus()) && hero.frame.isShown &&
            hero.frame.getLocalVisibleRect(heroVisibleRect) && heroVisibleRect.height() == hero.frame.height
    }

    private fun stopHeroRotation() {
        root.removeCallbacks(heroRotation)
        heroRotationScheduled = false
        attachedHero?.cancelPrefetch()
    }

    private fun updateHeroRotation(reset: Boolean = false) {
        if (reset || !canRotateHero()) stopHeroRotation()
        if (!heroRotationScheduled && canRotateHero()) {
            heroRotationScheduled = true
            attachedHero?.prefetchNext()
            root.postDelayed(heroRotation, HERO_ROTATE_MS)
        }
    }
    private var animator: ValueAnimator? = null
    private val dockFocusability = (dock as? ViewGroup)?.descendantFocusability
    private val navFocusability = (nav as? ViewGroup)?.descendantFocusability
    private var origin = floatArrayOf(0f, 0f, 0f, 0f)
    private var progress = 0f
    var isActive = false; private set
    private var closing = false
    private var warmed = false
    private var preparationGeneration = 0
    private var idleBuild: android.os.MessageQueue.IdleHandler? = null
    private val warmDrawRequest = Runnable { warmDraw() }
    private var warmDrawEnd: Runnable? = null
    private var warmFocusability: Int? = null

    private fun cancelPreparation() {
        preparationGeneration++
        idleBuild?.let { android.os.Looper.myQueue().removeIdleHandler(it) }; idleBuild = null
        overlay.removeCallbacks(warmDrawRequest)
        warmDrawEnd?.let(overlay::removeCallbacks); warmDrawEnd = null
        warmFocusability?.let { (overlay as? ViewGroup)?.descendantFocusability = it }
        warmFocusability = null
        overlay.alpha = 1f
        overlay.setLayerType(View.LAYER_TYPE_NONE, null)
    }
    private var paused = false
    private var artworkFrozen = false
    private var boundServices: List<Pair<String, Int>>? = null

    init {
        // Share the wallpaper/glass surface; home controls leave the viewport during the swipe.
        root.addView(overlay, root.indexOfChild(surface) + 1,
            FrameLayout.LayoutParams(-1, -1))
        overlay.addView(sidebar); overlay.addView(content)
        // The page's own glass sits over artwork, not the wallpaper: its ink stays white.
        LauncherInk.keepLight(overlay)
        sidebar.addView(text("Services", 13, true).apply {
            setTextColor(0xFFCED5DF.toInt()); setPadding(dp(8), 0, 0, 0)
        }, LinearLayout.LayoutParams(-1, dp(30)))
        val scroll = ScrollView(context).apply { clipChildren = false; clipToPadding = false; isFillViewport = false; isVerticalScrollBarEnabled = false; addView(serviceList) }
        sidebar.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        // The page stays built between openings; it is only hidden at rest.
        content.adapter = sections
        root.viewTreeObserver.addOnPreDrawListener(heroPreDraw)
        root.viewTreeObserver.addOnWindowFocusChangeListener(heroWindowFocus)
        root.doOnLayout { layout() }
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r-l != or-ol || b-t != ob-ot) layout()
        }
    }

    fun open() {
        if (isActive) { if (closing) animate(1f); return }
        cancelPreparation()
        isActive = true; closing = false
        android.util.Log.i("StreamingBrowser", "Opening streaming page")
        val position = IntArray(2); dock.getLocationInWindow(position)
        origin = floatArrayOf(position[0].toFloat(), position[1].toFloat(),
            (position[0] + dock.width).toFloat(), (position[1] + dock.height).toFloat())
        paused = false
        if (content.adapter == null) content.adapter = sections
        prepare()
        apply(0f)
        overlay.visibility = View.VISIBLE; overlay.requestFocus()
        (dock as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        (nav as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        dock.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        overlay.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        layout()
        // Lay out once, then start on the next vsync. Explicit buildLayer() blocks
        // the UI waiting on the RenderThread/GPU, adding a pause before every open.
        // The page stays transparent until late in the pour and renders lazily.
        root.doOnPreDraw {
            if (isActive && !closing && progress <= 0f) {
                root.postOnAnimation { if (isActive && !closing && progress <= 0f) animate(1f) }
            }
        }
        loadJob?.cancel()
        loadJob = scope.launch {
            services = withContext(Dispatchers.IO) { StreamingServices.installed(context) }
            if (!this@StreamingBrowserController.isActive) return@launch
            bindServices()
            selectService(selectedProvider.takeIf { p -> p == 0 || services.any { it.provider == p } } ?: 0, force = true)
        }
    }

    /**
     * Builds the page while home sits idle: row and tile holders a couple per idle pass,
     * then the catalog, then one hidden layout. Opening then only animates and binds.
     */
    fun prewarm() {
        if (warmed || isActive || paused) return
        warmed = true
        val ticket = preparationGeneration
        val portrait = Titles(emptyList(), false); val wide = Titles(emptyList(), true)
        val builds = ArrayDeque<() -> Unit>()
        builds += { content.recycledViewPool.putRecycledView(sections.createViewHolder(content, 0)) }
        repeat(3) { builds += { content.recycledViewPool.putRecycledView(sections.createViewHolder(content, 1)) } }
        repeat(8) { builds += { tilePool.putRecycledView(portrait.createViewHolder(content, TILE_PORTRAIT)) } }
        repeat(6) { builds += { tilePool.putRecycledView(wide.createViewHolder(content, TILE_WIDE)) } }
        val builder = android.os.MessageQueue.IdleHandler {
            if (ticket != preparationGeneration || isActive || paused) { builds.clear(); return@IdleHandler false }
            repeat(2) { builds.removeFirstOrNull()?.invoke() }
            if (builds.isEmpty()) { idleBuild = null; loadJob = scope.launch {
                // Qualified: a bare isActive here is the coroutine's, which is always true.
                services = withContext(Dispatchers.IO) { StreamingServices.installed(context) }
                if (ticket != preparationGeneration || paused || this@StreamingBrowserController.isActive) return@launch
                bindServices()
                loadPage()
                if (ticket != preparationGeneration || paused || this@StreamingBrowserController.isActive) return@launch
                if (content.adapter == null) content.adapter = sections
                sections.refresh()
                // Laid out but not drawn: artwork decodes now rather than during the swipe.
                overlay.visibility = View.INVISIBLE
                // Once the artwork has arrived, draw the page once so the first swipe has nothing to build.
                overlay.postDelayed(warmDrawRequest, WARM_DRAW_DELAY_MS)
            } }
            builds.isNotEmpty()
        }
        idleBuild = builder
        android.os.Looper.myQueue().addIdleHandler(builder)
    }

    /** Back on home after another app: rebuild what [pause] released, before the next swipe. */
    fun resume() {
        if (!paused || isActive) return
        paused = false
        prewarm()
    }

    /**
     * Draws the hidden page for two frames at 1/255 opacity, below what the screen can show, so
     * its views are recorded, its layer built and its artwork uploaded ahead of time. Without it
     * the first swipe after launch, or after returning from an app, stalled for about 300 ms.
     */
    private fun warmDraw() {
        if (isActive || paused || overlay.visibility != View.INVISIBLE) return
        val group = overlay as? ViewGroup
        val ticket = preparationGeneration
        warmFocusability = group?.descendantFocusability
        group?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        overlay.alpha = 1f / 255f; overlay.translationY = 0f
        overlay.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        overlay.visibility = View.VISIBLE
        var remainingFrames = 2
        val finish = object : Runnable {
            override fun run() {
                if (ticket != preparationGeneration) return
                if (--remainingFrames > 0) { overlay.postOnAnimation(this); return }
                warmDrawEnd = null
                if (!isActive && !paused) overlay.visibility = View.INVISIBLE
                overlay.setLayerType(View.LAYER_TYPE_NONE, null)
                warmFocusability?.let { group?.descendantFocusability = it }
                warmFocusability = null
                overlay.alpha = 1f
            }
        }
        warmDrawEnd = finish
        overlay.postOnAnimation(finish)
    }

    fun close(): Boolean {
        if (!isActive) return false
        stopHeroRotation()
        attachedHero?.finishMotion()
        selectionJob?.cancel(); loadJob?.cancel(); detailsJob?.cancel(); detailsDialog?.dismiss()
        // Keep late artwork deliveries from rebuilding the cached page mid-close.
        freezeArtwork(content)
        overlay.requestFocus(); animate(0f)
        return true
    }

    private fun freezeArtwork(view: View) {
        if (view is ImageView) { if (view.drawable == null) artworkFrozen = true; view.dispose() }
        if (view is ViewGroup) for (i in 0 until view.childCount) freezeArtwork(view.getChildAt(i))
    }

    fun pause() {
        stopHeroRotation()
        attachedHero?.finishMotion()
        cancelPreparation()
        paused = true
        warmed = false
        loadJob?.cancel(); selectionJob?.cancel(); detailsJob?.cancel(); detailsDialog?.dismiss()
        animator?.cancel(); animator = null
        if (isActive) finishClose(false)
        overlay.visibility = View.INVISIBLE
        // Keep lightweight metadata/holders, but return hidden artwork memory to other apps.
        content.adapter = null
        tilePool.clear()
        images.memoryCache?.clear()
        artworkFrozen = true
    }
    fun dispose() {
        pause()
        if (root.viewTreeObserver.isAlive) {
            root.viewTreeObserver.removeOnPreDrawListener(heroPreDraw)
            root.viewTreeObserver.removeOnWindowFocusChangeListener(heroWindowFocus)
        }
        images.shutdown(); root.removeView(overlay)
    }

    fun handleKey(event: KeyEvent, dockFocused: Boolean): Boolean {
        if (!isActive) return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val hero = attachedHero
                if (progress >= .999f && !closing && hero?.frame?.hasFocus() == true) {
                    hero.finishMotion()
                    pendingContentFocus = false
                    serviceButtons.firstOrNull { it.tag == selectedProvider }?.requestFocus()
                } else close()
            }
            return true
        }
        if (progress < .999f || closing) return event.keyCode in setOf(19,20,21,22,23,66)
        // Keep attribution in About without adding a footer to the service list.
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showCredits()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && dockFocused && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            serviceButtons.firstOrNull()?.requestFocus(); return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && dockFocused && event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            close(); return true
        }
        return false
    }

    private var laidOut = 0L
    private fun layout() {
        val size = root.width.toLong() shl 32 or root.height.toLong()
        if (size == laidOut) return
        laidOut = size
        sidebar.layoutParams = FrameLayout.LayoutParams(dp(154), root.height - dp(88)).apply {
            leftMargin = dp(42); topMargin = dp(44)
        }
        content.layoutParams = FrameLayout.LayoutParams(root.width - dp(254), root.height - dp(84)).apply {
            leftMargin = dp(210); topMargin = dp(42)
        }
    }

    private fun animate(target: Float) {
        animator?.cancel(); closing = target == 0f
        dock.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        overlay.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        val start = progress
        val length = ((if (target == 1f) OPEN_MS else CLOSE_MS) * abs(target - start)).toLong().coerceAtLeast(120L)
        // Glass consumes the published UI sample; continuous mode redraws duplicates
        // whenever the UI misses a vsync and competes with the native page for GPU time.
        surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = length; interpolator = LinearInterpolator()
            // Ease-out both ways: a swipe leaves at speed and settles, whether opening or closing.
            addUpdateListener {
                val t = it.animatedFraction
                val rest = 1f - t
                apply(start + (target - start) * (1f - rest * rest * rest), rest * rest)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    apply(target, 0f)
                    surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                    if (target == 0f) finishClose(true)
                    else {
                        closing = false; dock.setLayerType(View.LAYER_TYPE_NONE, null)
                        overlay.setLayerType(View.LAYER_TYPE_NONE, null)
                        sections.refresh(artworkFrozen); artworkFrozen = false
                        if (overlay.isFocused) serviceButtons.firstOrNull { it.tag == selectedProvider }?.requestFocus()
                    }
                }
            })
            start()
        }
    }
    private fun apply(value: Float, speed: Float = 0f) {
        progress = value
        renderer.browseFrame = BrowseGlassFrame(value, origin[0], origin[1], origin[2], origin[3], speed)
        // One sample moves home and the page as a single tall surface.
        val height = root.height.toFloat()
        val lift = BrowseMotion.homeLift(value, height)
        dock.translationY = -lift; nav.translationY = -lift; clock.translationY = clockRest() - lift
        onLift(lift)
        dock.alpha = 1f; nav.alpha = 1f; clock.alpha = 1f
        dock.scaleX = 1f; dock.scaleY = 1f
        overlay.translationY = BrowseMotion.sheetOffset(value, speed, density, height)
        overlay.alpha = 1f
        root.postInvalidateOnAnimation(); surface.requestRender()
    }
    private fun finishClose(restore: Boolean) {
        loadJob?.cancel(); selectionJob?.cancel(); detailsJob?.cancel(); detailsDialog?.dismiss()
        renderer.browseFrame = null
        // The last swipe frame was drawn at motion resolution; settle home at native resolution.
        surface.requestRender()
        renderer.panels[2].apply {
            left=origin[0]; top=origin[1]; right=origin[2]; bottom=origin[3]
            cornerRadius=context.resources.getDimension(R.dimen.dock_corner); flow=0f; dynamic=false; musicHost=false; musicJoin=0f
        }
        isActive=false; closing=false; progress=0f; pendingContentFocus=false
        android.util.Log.i("StreamingBrowser", "Streaming page closed")
        dock.translationY=0f; dock.scaleX=1f; dock.scaleY=1f; dock.alpha=1f
        dock.setLayerType(View.LAYER_TYPE_NONE, null)
        overlay.setLayerType(View.LAYER_TYPE_NONE, null)
        nav.alpha=1f; clock.alpha=1f; nav.translationY=0f; clock.translationY=clockRest(); onLift(0f)
        overlay.visibility=View.INVISIBLE; overlay.translationY=0f
        (dock as? ViewGroup)?.let { it.descendantFocusability = dockFocusability ?: ViewGroup.FOCUS_AFTER_DESCENDANTS }
        (nav as? ViewGroup)?.let { it.descendantFocusability = navFocusability ?: ViewGroup.FOCUS_AFTER_DESCENDANTS }
        renderer.panels[4].apply { left=0f; right=0f; top=0f; bottom=0f; dynamic=false }
        renderer.panels[5].apply { left=0f; right=0f; top=0f; bottom=0f; dynamic=false }
        warmed=true
        surface.renderMode=GLSurfaceView.RENDERMODE_WHEN_DIRTY
        root.postInvalidateOnAnimation(); surface.requestRender()
        if (restore) returnToDock()
    }

    private fun bindServices() {
        val keys = services.map { it.app.packageName to it.provider }
        if (keys == boundServices) {
            if (progress >= .999f && overlay.isFocused) serviceButtons.firstOrNull { it.tag == selectedProvider }?.requestFocus()
            return
        }
        boundServices = keys
        serviceList.removeAllViews(); serviceButtons.clear()
        fun add(service: StreamingService?) {
            val provider = service?.provider ?: 0
            val line = LinearLayout(context).apply {
                orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, dp(7), 0); isFocusable=true; isClickable=true
                clipChildren=false
            }
            val icon=ImageView(context).apply {
                scaleType=ImageView.ScaleType.FIT_CENTER; clipToOutline=true
                background=GradientDrawable().apply {
                    shape=GradientDrawable.OVAL
                    setColor(when(provider) {
                        8 -> 0xFFF5F5F5.toInt()
                        9 -> 0xFF009FD1.toInt()
                        else -> 0xFF13202D.toInt()
                    })
                }
            }
            line.addView(icon,LinearLayout.LayoutParams(dp(26),dp(26)))
            if (service == null) {
                icon.setPadding(dp(6),dp(6),dp(6),dp(6))
                icon.setImageResource(com.carter.glasslauncher.R.drawable.ic_browse_all)
                LauncherInk.symbol(icon, light = true)
            }
            else scope.launch {
                val art=AppArtLoader.load(context,service.app)
                val drawable=(art.icon ?: art.banner)?.constantState?.newDrawable(context.resources)?.mutate()
                // Square app icons fill the circular mask; TV banners fit inside it
                // so a wide service wordmark never gets cropped into a few letters.
                val ratio=(drawable?.intrinsicWidth ?: 0).toFloat()/(drawable?.intrinsicHeight ?: 1).coerceAtLeast(1)
                icon.scaleType=if(ratio in .85f..1.15f)ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
                icon.setImageDrawable(drawable)
            }
            line.addView(text(service?.app?.label ?: "For you",14,false),LinearLayout.LayoutParams(0,-2,1f).apply { leftMargin=dp(10) })
            line.defaultFocusHighlightEnabled=false
            line.background=android.graphics.drawable.StateListDrawable().apply{
                fun box(fill:Int,stroke:Int)=GradientDrawable().apply{
                    cornerRadius=dp(11).toFloat();setColor(fill);setStroke(dp(1),stroke)
                }
                addState(intArrayOf(android.R.attr.state_focused),box(0x38FFFFFF,0x80FFFFFF.toInt()))
                addState(intArrayOf(android.R.attr.state_selected),box(0x20FFFFFF,0x30FFFFFF))
                addState(intArrayOf(),android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            line.foreground=AppFocusDrawable(dp(11).toFloat(),density * .65f).apply{alpha=0}
            line.setOnFocusChangeListener { _, focused ->
                updateServiceRows()
                if (focused && isActive && !closing && !pendingContentFocus) {
                    selectionJob?.cancel(); selectionJob=scope.launch { delay(120); selectService(provider) }
                }
            }
            line.setOnClickListener { selectionJob?.cancel(); selectService(provider); focusContent() }
            line.setOnKeyListener { _, key, event ->
                if (event.action != KeyEvent.ACTION_DOWN) false else when(key) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { selectionJob?.cancel(); selectService(provider); focusContent(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> true
                    KeyEvent.KEYCODE_DPAD_UP -> if (serviceButtons.firstOrNull() === line) { close(); true } else false
                    else -> false
                }
            }
            serviceList.addView(line,LinearLayout.LayoutParams(-1,dp(40)).apply { bottomMargin=dp(3) })
            line.tag=provider; serviceButtons+=line
        }
        add(null); services.forEach { add(it) }
        if (progress >= .999f && overlay.isFocused) serviceButtons.firstOrNull { it.tag == selectedProvider }?.requestFocus()
    }

    private fun selectedServices()=if(selectedProvider==0)services else services.filter{it.provider==selectedProvider}
    private fun updateServiceRows() {
        // Both visual layers follow focus in the same event. The catalog debounce
        // controls data loading only; it must not leave a gray box on the previous row.
        val visualProvider = serviceButtons.firstOrNull { it.isFocused }?.tag ?: selectedProvider
        serviceButtons.forEach { row ->
            row.isSelected = row.tag == visualProvider
            row.foreground?.alpha=if(row.isFocused)255 else 0
        }
    }
    private fun selectService(provider: Int, force: Boolean=false) {
        if (!force && selectedProvider==provider && page!=null) return
        val switched = selectedProvider != provider
        selectedProvider=provider
        android.util.Log.i("StreamingBrowser", "Service filter=$provider")
        updateServiceRows()
        loadJob?.cancel()
        // Same service: keep showing its titles while they revalidate.
        if (switched || page == null) {
            page=catalog.cachedPage(selectedServices())
            message=if(page==null)"Finding your next watch…" else if(page!!.offline)"Saved picks · ${catalog.region}" else "Movies and shows on your services"
            if (progress >= .999f) sections.refresh()
        }
        loadJob=scope.launch {
            loadPage()
            if(this@StreamingBrowserController.isActive && !closing && progress >= .999f)sections.refresh()
        }
    }
    private suspend fun loadPage() {
        try {
            page=catalog.load(selectedServices())
            message=when {
                services.isEmpty()->"Install a streaming app to browse its titles here."
                !catalog.configured->"Open a service to explore its catalog."
                page!!.popular.isEmpty()->"No catalog available right now. Try another service or check your connection."
                page!!.offline->"Saved picks · ${catalog.region}"
                else->"Movies and shows on your services"
            }
        } catch(e: CancellationException){throw e}
        catch(e: Exception){ message="Couldn't load titles. Select a service to try again."; page=CatalogPage(emptyList(),emptyList(),emptyList(),false) }
    }
    private fun restoreHeroPosition() {
        val manager=content.layoutManager as LinearLayoutManager
        // Focus recovery also runs after layout. Do not schedule another layout
        // when the banner is already at its resting offset.
        if(manager.findFirstVisibleItemPosition()==0 && manager.findViewByPosition(0)?.top==content.paddingTop)return
        content.stopScroll()
        manager.scrollToPositionWithOffset(0,0)
    }
    private fun focusContent() {
        pendingContentFocus = true
        restoreHeroPosition()
        fun focus() {
            if (!isActive || closing || !pendingContentFocus) return
            val action = content.findViewHolderForAdapterPosition(0)?.itemView
                ?.findViewWithTag<View>("hero-action")
            if (action?.requestFocus() == true) pendingContentFocus = false
        }
        content.doOnNextLayout { focus() }
        content.requestLayout()
        content.post { focus() }
    }

    private fun moveSection(from:Int,direction:Int,column:Int=0) {
        val target=generateSequence(from+direction){it+direction}
            .takeWhile{it in sections.rows.indices}
            .firstOrNull{it==0 || sections.rows[it].items.isNotEmpty()} ?: return
        if(target==0){focusContent();return}
        content.stopScroll()
        (content.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(target,0)
        fun focusRow(){
            (content.findViewHolderForAdapterPosition(target) as? Row)?.focusAt(column)
        }
        content.doOnNextLayout{focusRow()}
        content.requestLayout()
        content.post{focusRow()}
    }

    private fun showTitle(title: CatalogTitle) {
        stopHeroRotation()
        detailsJob?.cancel()
        detailsJob=scope.launch {
            val available=try { catalog.servicesFor(title,selectedServices()) }
                catch(e: CancellationException){throw e}
                catch(e: Exception){emptyList()}
            if(!this@StreamingBrowserController.isActive || closing)return@launch
            val text=buildString { append(title.overview.ifBlank { title.history?.subtitle.orEmpty() }); if(available.isEmpty())append("\n\nAvailability couldn't be confirmed for your installed services.") }
            detailsDialog=AlertDialog.Builder(context).setTitle(title.title).setMessage(text)
                .setNegativeButton("Back",null)
                .apply {
                    if(available.size==1)setPositiveButton("Open ${available[0].app.label}"){_,_->launchTitle(title,available[0])}
                    else if(available.size>1)setNeutralButton("Choose service"){_,_->
                        detailsDialog=AlertDialog.Builder(context).setTitle("Watch on")
                            .setItems(available.map{"Open ${it.app.label}"}.toTypedArray()){_,i->launchTitle(title,available[i])}.show()
                    }
                }.show()
        }
    }
    private fun launchTitle(title:CatalogTitle,service:StreamingService){
        val link=title.history?.deepLinkUri
        val intent=if(link!=null)Intent(Intent.ACTION_VIEW,android.net.Uri.parse(link)).setPackage(service.app.packageName)
            else service.app.launchIntent
        intent?.let(openApp)
    }
    private fun showCredits(){
        val credits = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(12))
            addView(ImageView(context).apply {
                setImageResource(com.carter.glasslauncher.R.drawable.tmdb_logo)
                contentDescription = "TMDB"
                scaleType = ImageView.ScaleType.FIT_START
            }, LinearLayout.LayoutParams(dp(110), dp(15)))
            addView(text("Movie and TV data and images: TMDB. Streaming availability: JustWatch.\n\nThis product uses the TMDB API but is not endorsed or certified by TMDB.\n\nCatalog region: ${catalog.region}. Installed apps determine the services shown; availability and subscriptions can vary.\n\nRecommendations use available TV watch history. Without history, popular picks are shown.", 14, false),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        }
        detailsDialog=AlertDialog.Builder(context).setTitle("About this catalog").setView(credits)
            .setPositiveButton("Done",null).show()
    }

    private data class Section(val heading:String,val items:List<CatalogTitle>,val landscape:Boolean=false)
    private fun tileWidth(landscape:Boolean)=dp(if(landscape)236 else 140)
    private fun tileImageHeight(landscape:Boolean)=if(landscape)tileWidth(true)*9/16 else tileWidth(false)*3/2
    private fun tileHeight(landscape:Boolean)=tileImageHeight(landscape)
    private inner class Sections:RecyclerView.Adapter<RecyclerView.ViewHolder>(){
        init { setHasStableIds(true) }
        override fun getItemId(position:Int)=if(position==0)0L else rows[position].heading.hashCode().toLong()
        var rows=emptyList<Section>()
        private var shownMessage=""
        /** Rebinds only when the titles or message changed; [force] refills frozen artwork. */
        fun refresh(force:Boolean=false){
            val restoreContent = content.hasFocus() || pendingContentFocus
            val p=page
            val previousRows=rows
            val next=buildList {
                add(Section("Popular",p?.popular.orEmpty()))
                if(p!=null)add(Section("Continue Watching",p.continuing,true))
                if(p!=null && p.popular.isNotEmpty())add(Section("You may like",p.discoveries.ifEmpty{p.popular}.take(18)))
            }
            if(force || next!=rows || message!=shownMessage){
                rows=next; shownMessage=message
                notifyDataSetChanged()
            }
            // A no-op refresh must not yank focus/scroll back to the top carousel.
            if (restoreContent && (force || next!=previousRows || pendingContentFocus)) focusContent()
        }
        override fun getItemCount()=rows.size.coerceAtLeast(1)
        override fun getItemViewType(position:Int)=if(position==0)0 else 1
        override fun onCreateViewHolder(parent:ViewGroup,type:Int):RecyclerView.ViewHolder=if(type==0)Hero() else Row()
        override fun onBindViewHolder(holder:RecyclerView.ViewHolder,position:Int){
            if(holder is Hero)holder.bind(rows.getOrNull(0)?.items.orEmpty())
            else (holder as Row).bind(rows[position])
        }
        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            if (holder is Hero) { attachedHero = holder; updateHeroRotation() }
        }
        override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
            if (holder === attachedHero) { stopHeroRotation(); (holder as? Hero)?.finishMotion(); attachedHero = null }
        }
        override fun onViewRecycled(holder:RecyclerView.ViewHolder){
            if(holder is Hero){
                if (holder === attachedHero) { stopHeroRotation(); (holder as? Hero)?.finishMotion(); attachedHero = null }
                holder.recycle()
            } else (holder as Row).list.swapAdapter(null,true)
        }
    }
    /** The centered photograph stays 16:9; the row also leaves room for its shadow. */
    private inner class HeroFrame : FrameLayout(context) {
        init { setWillNotDraw(false) }
        override fun getLeftFadingEdgeStrength() = 1f
        override fun getRightFadingEdgeStrength() = 1f
        override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
            super.onSizeChanged(w, h, oldW, oldH)
            // Fade only the exposed wings. The centered photo and controls stay opaque.
            setFadingEdgeLength((w * (1f - HERO_CARD_FRACTION) * .5f).toInt())
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = View.MeasureSpec.getSize(widthMeasureSpec)
            val cardWidth = (width * HERO_CARD_FRACTION).toInt().coerceAtLeast(1)
            val cardHeight = (cardWidth * 9 / 16).coerceAtLeast(1)
            for (i in 0 until childCount) {
                (getChildAt(i).layoutParams as FrameLayout.LayoutParams).apply {
                    this.width = cardWidth; height = cardHeight; gravity = Gravity.CENTER
                }
            }
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(
                cardHeight + dp(32), View.MeasureSpec.EXACTLY))
        }
    }
    private inner class Hero : RecyclerView.ViewHolder(HeroFrame()) {
        val frame = itemView as FrameLayout
        private var titles = emptyList<CatalogTitle>()
        private var selected = 0
        private var prefetch: Disposable? = null
        private val allCards = List(4) { DeckCard() }
        private var cards = allCards.take(3)
        private var spare = allCards.last()
        var isMoving = false; private set
        private var motionGeneration = 0
        private var queuedDirection = 0
        val canAdvance: Boolean get() = titles.size > 1
        private val motionCurve = androidx.core.view.animation.PathInterpolatorCompat.create(.22f, .7f, .18f, 1f)
        private val chrome = FrameLayout(context).apply {
            clipChildren = false; elevation = dp(40).toFloat()
        }
        private val metadata = text("", 10, false).apply { LauncherInk.artworkText(this) }
        private val title = text("", 24, true).apply {
            LauncherInk.artworkText(this)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setAutoSizeTextTypeUniformWithConfiguration(17, 24, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        private val action = text("Explore title", 13, true).apply {
            id = View.generateViewId(); tag = "hero-action"; gravity = Gravity.CENTER
            setPadding(dp(18), 0, dp(18), 0)
            background = android.graphics.drawable.StateListDrawable().apply {
                fun frost(fill: Int, rim: Int) = pill(fill, 10).apply { setStroke(dp(1), rim) }
                addState(intArrayOf(android.R.attr.state_focused), frost(0x70EDF4FA, 0xCCFFFFFF.toInt()))
                addState(intArrayOf(), frost(0x52EDF4FA, 0x55FFFFFF))
            }
            setTextColor(Color.WHITE); defaultFocusHighlightEnabled = false
            isFocusable = true; isClickable = true
        }
        private val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8))
            clipChildren = false; clipToPadding = false
        }

        init {
            frame.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
            frame.clipChildren = true
            allCards.forEach { frame.addView(it.frame, FrameLayout.LayoutParams(1, 1, Gravity.CENTER)) }
            frame.addView(chrome, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
            copy.addView(metadata, LinearLayout.LayoutParams(-1, dp(13)))
            copy.addView(title, LinearLayout.LayoutParams(-1, dp(30)))
            copy.addView(action, LinearLayout.LayoutParams(-2, dp(36)).apply { topMargin = dp(7) })
            chrome.addView(copy, FrameLayout.LayoutParams(-1, dp(102), Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(12)
            })
            action.setOnFocusChangeListener { _, focused ->
                action.animate().scaleX(if (focused) 1.035f else 1f).scaleY(if (focused) 1.035f else 1f)
                    .translationZ(if (focused) dp(8).toFloat() else 0f).setDuration(140).start()
                updateHeroRotation(reset = focused)
            }
            action.setOnKeyListener { _, key, event ->
                when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (event.action == KeyEvent.ACTION_DOWN) advance(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (event.action == KeyEvent.ACTION_DOWN) close()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (event.action == KeyEvent.ACTION_DOWN) moveSection(0, 1)
                        true
                    }
                    else -> false
                }
            }
            frame.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                if (r - l != oldR - oldL || b - t != oldB - oldT) finishMotion()
            }
        }

        private fun itemAt(offset: Int): CatalogTitle? = if (titles.isEmpty()) null else
            titles[Math.floorMod(selected + offset, titles.size)]
        private fun artworkWidth(): Int {
            val width = frame.width.takeIf { it > 0 } ?: run {
                val pageWidth = content.width.takeIf { it > 0 } ?:
                    ((root.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels) - dp(254))
                pageWidth - content.paddingLeft - content.paddingRight
            }
            return (width * HERO_CARD_FRACTION).toInt().coerceAtLeast(1)
        }
        private fun artworkSource(item: CatalogTitle): String? {
            val backdrop = item.backdrop ?: return item.poster
            return if (backdrop.startsWith("https://image.tmdb.org/t/p/w780/"))
                backdrop.replaceFirst("/w780/", "/w1280/") else backdrop
        }
        fun cancelPrefetch() { prefetch?.dispose(); prefetch = null }
        fun prefetchNext() {
            cancelPrefetch()
            if (!canAdvance || isMoving) return
            // The immediate neighbours already have artwork. Warm just the incoming edge card.
            val source = itemAt(2)?.let(::artworkSource) ?: return
            val width = artworkWidth()
            prefetch = images.enqueue(ImageRequest.Builder(context).data(source)
                .size(width, (width * 9 / 16).coerceAtLeast(1)).scale(coil.size.Scale.FIT)
                .allowHardware(true).build())
        }
        private fun place(card: DeckCard, slot: Int, animate: Boolean, onEnd: (() -> Unit)? = null) {
            val distance = abs(slot)
            val scale = when (distance) { 0 -> 1f; 1 -> .84f; else -> .70f }
            val alpha = if (distance < 2) 1f else 0f
            val turn = when (distance) { 0 -> 0f; 1 -> 32f; else -> 58f }
            val rotation = if (slot < 0) turn else -turn
            val x = slot * artworkWidth() * .76f
            val y = dp(9).toFloat() * distance
            val z = dp(if (distance == 0) 12 else if (distance == 1) 2 else 0).toFloat()
            if (animate) {
                val animation = card.frame.animate().translationX(x).translationY(y).translationZ(z)
                    .rotationY(rotation).scaleX(scale).scaleY(scale).alpha(alpha).setStartDelay(0)
                    .setDuration(HERO_MOVE_MS).setInterpolator(motionCurve)
                    // Cache the unchanged photo/gradient while its transform moves. Android
                    // restores the previous layer after completion or cancellation.
                    .withLayer()
                if (onEnd != null) animation.withEndAction { onEnd() }
                animation.start()
            } else card.frame.apply {
                translationX = x; translationY = y; translationZ = z
                rotationY = rotation; scaleX = scale; scaleY = scale; this.alpha = alpha
            }
        }
        /** Cancelling always lands on the chosen title; stale callbacks cannot move the next page. */
        fun finishMotion() {
            motionGeneration++; isMoving = false; queuedDirection = 0
            allCards.forEach { it.frame.animate().cancel() }
            copy.animate().cancel(); copy.alpha = 1f
            cards.forEachIndexed { i, card ->
                place(card, i - 1, false)
                if (!canAdvance && i != 1) card.frame.alpha = 0f
            }
            spare.recycle(); spare.frame.alpha = 0f
        }
        fun recycle() {
            finishMotion(); cancelPrefetch(); allCards.forEach { it.recycle() }
        }
        fun advance(direction: Int) {
            if (!canAdvance) return
            val step = if (direction < 0) -1 else 1
            if (isMoving) { queuedDirection = step; return }
            stopHeroRotation()
            val old = cards
            val incoming = spare
            selected = Math.floorMod(selected + step, titles.size)
            incoming.bind(itemAt(step))
            place(incoming, step * 2, false)
            cards = if (step > 0) listOf(old[1], old[2], incoming) else listOf(incoming, old[0], old[1])
            spare = if (step > 0) old[0] else old[2]
            isMoving = true
            val generation = ++motionGeneration
            copy.animate().cancel(); copy.alpha = 0f
            bindCopy()
            copy.animate().alpha(1f).setStartDelay(160).setDuration(220).start()
            place(cards[0], -1, true); place(cards[2], 1, true)
            place(spare, -step * 2, true)
            place(cards[1], 0, true) {
                if (generation == motionGeneration && isMoving) {
                    val queued = queuedDirection
                    finishMotion()
                    if (queued != 0 && isActive && !closing && !paused) advance(queued)
                    else updateHeroRotation(reset = true)
                }
            }
        }
        fun bind(items: List<CatalogTitle>) {
            finishMotion()
            if (items.map { it.key } != titles.map { it.key }) selected = 0
            titles = items
            frame.isHorizontalFadingEdgeEnabled = canAdvance
            cards.forEachIndexed { i, card -> card.bind(if (i == 1 || canAdvance) itemAt(i - 1) else null) }
            finishMotion(); bindCopy()
            updateHeroRotation(reset = true)
        }
        private fun bindCopy() {
            val item = itemAt(0)
            metadata.text = item?.let { titleMetadata(it) } ?: message
            title.text = item?.title ?: if (selectedProvider == 0) "A little more to explore"
                else selectedServices().firstOrNull()?.app?.label.orEmpty()
            action.text = if (item == null) "Refresh titles" else "Explore title"
            action.contentDescription = if (item == null) "Refresh titles" else "Explore ${item.title}"
            action.setOnClickListener {
                if (!isMoving) { if (item != null) showTitle(item) else selectService(selectedProvider, true) }
            }
        }
        private inner class DeckCard {
            val frame = FrameLayout(context).apply {
                background = pill(0xFF1A2633.toInt(), 20); clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                cameraDistance = dp(1800).toFloat()
                applyTileLiftShadow(); alpha = 0f
            }
            val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            private val fallback = text("", 18, true).apply {
                LauncherInk.artworkText(this)
                gravity = Gravity.CENTER; maxLines = 3; setPadding(dp(18), dp(12), dp(18), dp(12))
            }
            var boundKey: String? = null; private set
            init {
                frame.addView(image, FrameLayout.LayoutParams(-1, -1))
                frame.addView(fallback, FrameLayout.LayoutParams(-1, -1))
                frame.addView(View(context).apply { background = textFade() },
                    FrameLayout.LayoutParams(-1, dp(145), Gravity.BOTTOM))
            }
            fun bind(item: CatalogTitle?) {
                val same = boundKey == item?.key
                boundKey = item?.key
                fallback.text = item?.title.orEmpty()
                val source = item?.let(::artworkSource)
                fallback.visibility = if (source == null) View.VISIBLE else View.GONE
                if (source == null) { image.dispose(); image.setImageDrawable(null); return }
                val width = artworkWidth()
                val key = boundKey
                image.load(source, images) {
                    size(width, (width * 9 / 16).coerceAtLeast(1)); scale(coil.size.Scale.FIT)
                    allowHardware(true); crossfade(false); placeholder(if (same) image.drawable else null)
                    listener(onSuccess = { _, _ -> if (boundKey == key) fallback.visibility = View.GONE },
                        onError = { _, _ -> if (boundKey == key) fallback.visibility = View.VISIBLE })
                }
            }
            fun recycle() {
                boundKey = null; image.dispose(); image.setImageDrawable(null); fallback.text = ""
            }
        }
    }
    /** Fade the viewport, outside the list's focus/shadow gutter. */
    private inner class TitleRowFrame : FrameLayout(context) {
        var list: RecyclerView? = null
        init {
            clipChildren = false
            setWillNotDraw(false)
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(40))
        }
        private fun edgeStrength(left: Boolean): Float {
            val row = list ?: return 0f
            if (!row.canScrollHorizontally(if (left) -1 else 1)) return 0f
            val selected = row.focusedChild ?: return 1f
            // Reserve the full enlarged card and its shadow, including while its
            // focus animation is still settling. The opposite edge keeps fading.
            val growth = selected.width * (TITLE_FOCUS_SCALE - 1f) * .5f
            val gap = if (left) row.left + selected.left + selected.translationX - growth
                else width - row.left - selected.right - selected.translationX - growth
            return ((gap - dp(8)) / horizontalFadingEdgeLength.coerceAtLeast(1)).coerceIn(0f, 1f)
        }
        override fun getLeftFadingEdgeStrength() = edgeStrength(true)
        override fun getRightFadingEdgeStrength() = edgeStrength(false)
        override fun requestChildFocus(child: View, focused: View?) {
            super.requestChildFocus(child, focused)
            invalidate()
        }
        override fun clearChildFocus(child: View) {
            super.clearChildFocus(child)
            invalidate()
        }
    }
    private inner class Row:RecyclerView.ViewHolder(LinearLayout(context)){
        val frame=itemView as LinearLayout
        val label=text("",17,true)
        private val viewport=TitleRowFrame()
        val list=RecyclerView(context).apply{
            isHorizontalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER
            layoutManager=LinearLayoutManager(context,RecyclerView.HORIZONTAL,false).apply{initialPrefetchItemCount=1}
            clipToPadding=false;clipChildren=false;setPadding(dp(14),dp(12),dp(14),dp(12));itemAnimator=null
            addOnScrollListener(object:RecyclerView.OnScrollListener(){
                override fun onScrolled(recyclerView:RecyclerView,dx:Int,dy:Int){viewport.invalidate()}
            })
            setItemViewCacheSize(2);setRecycledViewPool(tilePool)
        }
        init{
            viewport.list=list
            viewport.addView(list,FrameLayout.LayoutParams(-1,-1))
            frame.orientation=LinearLayout.VERTICAL;frame.clipChildren=false
            frame.addView(label,LinearLayout.LayoutParams(-1,dp(27)))
            frame.addView(viewport,LinearLayout.LayoutParams(-1,-1))
        }
        fun bind(section:Section){
            val listHeight=if(section.items.isEmpty())dp(69) else tileHeight(section.landscape)+dp(32)
            frame.layoutParams=RecyclerView.LayoutParams(-1,dp(27)+listHeight).apply{bottomMargin=dp(10)}
            viewport.layoutParams=LinearLayout.LayoutParams(-1,listHeight)
            label.text=section.heading
            list.isFocusable = section.items.isNotEmpty()
            val current=list.adapter
            when {
                section.items.isEmpty() -> if(current !is EmptyRow) list.swapAdapter(EmptyRow(),true)
                current is Titles && current.landscape==section.landscape -> current.update(section.items)
                else -> list.swapAdapter(Titles(section.items,section.landscape),true)
            }
            viewport.invalidate()
        }
        fun focusAt(column:Int){
            val count=list.adapter?.itemCount ?: 0
            if(count==0)return
            val position=column.coerceIn(0,count-1)
            if(list.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()!=true){
                (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position,0)
                list.doOnNextLayout{list.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()}
                list.requestLayout()
            }
        }
    }
    private inner class Empty:RecyclerView.ViewHolder(text("Your in-progress shows will appear here when a service shares watch history.",14,false).apply {
        layoutParams=RecyclerView.LayoutParams(dp(650),dp(56))
        setPadding(dp(18),dp(12),dp(18),dp(12)); setTextColor(0xFFCCD7E5.toInt())
        background=glass(0x323C526D,0x26253247,12)
    })
    private inner class EmptyRow:RecyclerView.Adapter<Empty>(){
        override fun getItemCount()=1
        override fun getItemViewType(position:Int)=TILE_EMPTY
        override fun onCreateViewHolder(parent:ViewGroup,type:Int)=Empty()
        override fun onBindViewHolder(holder:Empty,position:Int)=Unit
    }
    private inner class Titles(private var titles:List<CatalogTitle>,val landscape:Boolean):RecyclerView.Adapter<Tile>(){
        fun update(items:List<CatalogTitle>){ if(items!=titles){ titles=items; notifyDataSetChanged() } }
        override fun getItemViewType(position:Int)=if(landscape)TILE_WIDE else TILE_PORTRAIT
        override fun getItemCount()=titles.size
        override fun onCreateViewHolder(parent:ViewGroup,type:Int)=Tile(landscape)
        override fun onBindViewHolder(holder:Tile,position:Int){holder.bind(titles[position],position)}
        override fun onViewRecycled(holder:Tile){holder.recycle()}
    }
    private inner class Tile(private val landscape:Boolean):RecyclerView.ViewHolder(FrameLayout(context)){
        val frame=itemView as FrameLayout
        val image=ImageView(context).apply{scaleType=ImageView.ScaleType.FIT_CENTER}
        // Keep the title for accessibility and for artwork that is unavailable.
        private val fallback=text("",16,true).apply{
            LauncherInk.artworkText(this)
            gravity=Gravity.CENTER;maxLines=3;setPadding(dp(10),dp(8),dp(10),dp(8));visibility=View.GONE
        }
        private var bar:ProgressBar?=null
        private var artworkJob:Job?=null
        init{
            frame.layoutParams=RecyclerView.LayoutParams(tileWidth(landscape),tileHeight(landscape)).apply{
                rightMargin=dp(16);topMargin=dp(4);bottomMargin=dp(4)
            }
            frame.background=pill(0xFF142030.toInt(),15);frame.clipToOutline=true;frame.isFocusable=true;frame.isClickable=true
            frame.applyTileLiftShadow()
            frame.addView(image,FrameLayout.LayoutParams(-1,-1))
            frame.addView(fallback,FrameLayout.LayoutParams(-1,-1))
            focusStyle(frame,15,scale=TITLE_FOCUS_SCALE) {
                ((frame.parent as? RecyclerView)?.parent as? TitleRowFrame)?.invalidate()
            }
        }
        fun recycle(){
            artworkJob?.cancel(); artworkJob=null
            image.dispose();image.setImageDrawable(null)
        }
        private fun loadArtwork(source:String){
            image.load(source,images){
                size(tileWidth(landscape),tileImageHeight(landscape));allowHardware(true)
                listener(onStart={fallback.visibility=View.GONE},onSuccess={_,_->fallback.visibility=View.GONE},onError={_,_->fallback.visibility=View.VISIBLE})
            }
        }
        fun bind(item:CatalogTitle,position:Int){
            artworkJob?.cancel();artworkJob=null
            frame.doOnLayout {
                frame.pivotX=frame.width*.5f;frame.pivotY=frame.height*.5f
            }
            frame.animate().cancel()
            frame.scaleX=if(frame.hasFocus())TITLE_FOCUS_SCALE else 1f
            frame.scaleY=frame.scaleX
            frame.translationZ=if(frame.hasFocus())dp(8).toFloat() else 0f
            fallback.text=item.title
            fallback.visibility=View.GONE
            frame.contentDescription="${item.title}. ${titleMetadata(item)}. Explore title"
            val source=if(landscape)item.backdrop ?: item.poster else item.poster ?: item.backdrop
            if(source!=null)loadArtwork(source)
            else {
                image.dispose();image.setImageDrawable(null);fallback.visibility=View.VISIBLE
                item.history?.let { record ->
                    artworkJob=scope.launch {
                        val resolved=catalog.artworkFor(record) ?: return@launch
                        ensureActive()
                        if(this@StreamingBrowserController.isActive && !closing && progress>=.999f)loadArtwork(resolved)
                        else artworkFrozen=true
                    }
                }
            }
            val h=item.history
            if(h!=null && h.durationMs>0){
                val b=bar ?: ProgressBar(context,null,android.R.attr.progressBarStyleHorizontal).apply{
                    max=1000;progressTintList=android.content.res.ColorStateList.valueOf(0xFF85DAF5.toInt())
                    frame.addView(this,FrameLayout.LayoutParams(-1,dp(3),Gravity.BOTTOM).apply{leftMargin=dp(8);rightMargin=dp(8);bottomMargin=dp(3)})
                }.also{bar=it}
                b.visibility=View.VISIBLE
                b.progress=(h.positionMs.toFloat()/h.durationMs*1000).toInt().coerceIn(0,1000)
            } else bar?.visibility=View.GONE
            frame.setOnClickListener{showTitle(item)}
            frame.setOnKeyListener{_,key,e->
                if(e.action!=KeyEvent.ACTION_DOWN)false else when {
                    key==KeyEvent.KEYCODE_DPAD_LEFT && position==0->{serviceButtons.firstOrNull{it.tag==selectedProvider}?.requestFocus();true}
                    key==KeyEvent.KEYCODE_DPAD_UP || key==KeyEvent.KEYCODE_DPAD_DOWN->{
                        val section=content.findContainingViewHolder(frame)?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                        if(section!=RecyclerView.NO_POSITION)moveSection(section,if(key==KeyEvent.KEYCODE_DPAD_UP)-1 else 1,position)
                        true
                    }
                    else->false
                }
            }
        }
    }

    private fun textFade()=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0x000A1018,0x450A1018,0xE60A1018.toInt()))

    private fun titleMetadata(item:CatalogTitle)=listOfNotNull(
        if(item.history!=null)"Continue watching" else if(item.type=="tv")"TV series" else "Movie",
        item.year.takeIf{it.isNotBlank()}
    ).joinToString("  ·  ")
    private fun pill(color:Int,radius:Int=40)=GradientDrawable().apply{setColor(color);cornerRadius=dp(radius).toFloat()}

    private fun text(value:String,size:Int,bold:Boolean)=TextView(context).apply{
        text=value;textSize=size.toFloat();setTextColor(Color.WHITE)
        if(bold)typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
        includeFontPadding=false;gravity=Gravity.CENTER_VERTICAL
        LauncherInk.text(this, light = true)
    }
    private fun glass(top:Int,bottom:Int,radius:Int)=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(top,bottom)).apply{
        cornerRadius=dp(radius).toFloat();setStroke(dp(1),0x508FAAC3)
    }
    private fun focusStyle(view:View,radius:Int,scale:Float=1.025f,onFocus:((Boolean)->Unit)?=null){
        view.defaultFocusHighlightEnabled=false
        val light=AppFocusDrawable(dp(radius).toFloat(),density,1.7f).apply{alpha=0}
        view.foreground=light
        view.setOnFocusChangeListener{_,focused->
            light.alpha=if(focused)255 else 0
            view.animate().scaleX(if(focused)scale else 1f).scaleY(if(focused)scale else 1f)
                .translationZ(if(focused)dp(8).toFloat() else 0f).setDuration(140).start()
            onFocus?.invoke(focused)
        }
    }

    private companion object {
        private const val HERO_ROTATE_MS = 4_500L
        private const val HERO_MOVE_MS = 420L
        private const val HERO_CARD_FRACTION = .74f
        private const val WARM_DRAW_DELAY_MS = 2500L
        const val OPEN_MS = 620L
        const val CLOSE_MS = 560L
        const val TILE_PORTRAIT = 0
        const val TILE_WIDE = 1
        const val TILE_EMPTY = 2
        const val TITLE_FOCUS_SCALE = 1.08f
    }
}
