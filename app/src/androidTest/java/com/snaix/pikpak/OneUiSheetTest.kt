package com.snaix.pikpak

import android.app.UiAutomation
import android.app.Activity
import android.animation.ValueAnimator
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDragHandleView
import com.google.android.material.textfield.TextInputLayout
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class OneUiSheetTest {
    @Test
    @SdkSuppress(minSdkVersion = 30)
    @Suppress("DEPRECATION") // Apply a test-process font scale without changing the phone.
    fun largeTextSheetScrollsAndExposesAccessibilityFocus() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instrument.targetContext, SettingsActivity::class.java)
        val title = "文件操作"
        val first = "把選中的檔案複製到這部裝置的暫存資料夾，並保留原本的資料夾結構"
        val last = "最後一個測試操作"
        val automation = instrument.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalServiceInfo = automation.serviceInfo
        val serviceInfo = automation.serviceInfo
        serviceInfo.flags = serviceInfo.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo
        try {
            launchFixtureActivity(SettingsActivity::class.java, intent).use { scenario ->
                val displayId = scenario.onActivity { checkNotNull(it.display).displayId }
                val touchExploration = scenario.onActivity {
                    it.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
                }
                if (InstrumentationRegistry.getArguments().getString("requireTouchExploration") == "true") {
                    assertTrue("Enable TalkBack before testing accessibility focus", touchExploration)
                }
                val originalConfiguration = scenario.onActivity { Configuration(it.resources.configuration) }
                val originalMetrics = scenario.onActivity { DisplayMetrics().apply { setTo(it.resources.displayMetrics) } }
                val sheet = CloudActionSheet().apply {
                    heading = title
                    actions = (listOf(first) + (1..22).map { "測試操作 $it" } + last).map { label ->
                        Choice(label, Symbol.Copy) { error("Focusing an action must not run it") }
                    }
                }
                try {
                    scenario.onActivity { activity ->
                        val largeText = Configuration(originalConfiguration).apply { fontScale = 1.5f }
                        activity.resources.updateConfiguration(largeText, originalMetrics)
                        sheet.showNow(activity.supportFragmentManager, CloudActionSheet.TAG)
                    }
                    val options = scenario.onActivity { checkNotNull(sheet.view).findViewById<ListView>(R.id.cloud_sheet_actions) }
                    expect(scenario) { options.childCount > 0 && options.canScrollVertically(1) }
                    scenario.onActivity {
                        assertEquals(1.5f, options.resources.configuration.fontScale, 0f)
                        val layout = checkNotNull((options.getChildAt(0) as TextView).layout)
                        assertTrue("The long action should wrap at large text size", layout.lineCount > 1)
                        assertEquals(first.length, layout.getLineEnd(layout.lineCount - 1))
                        assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                    }

                    val heading = awaitNode(automation, displayId, title)
                    assertTrue(heading.isHeading)
                    checkAccessibleAction(automation, displayId, first, touchExploration)

                    val headingView = scenario.onActivity { checkNotNull(sheet.view).findViewById<TextView>(R.id.cloud_sheet_title) }
                    val headingTop = scenario.onActivity { IntArray(2).also(headingView::getLocationInWindow)[1] }
                    scenario.onActivity { options.setSelection(options.count - 1) }
                    checkAccessibleAction(automation, displayId, last, touchExploration)
                    expect(scenario) { options.lastVisiblePosition == options.count - 1 && !options.canScrollVertically(1) }
                    scenario.onActivity {
                        assertEquals(headingTop, IntArray(2).also(headingView::getLocationInWindow)[1])
                        val finalRow = options.getChildAt(options.count - 1 - options.firstVisiblePosition) as TextView
                        assertTextFullyVisible(finalRow, checkNotNull(sheet.dialog as? BottomSheetDialog))
                    }
                    scenario.onActivity { checkNotNull(sheet.dialog).cancel() }
                    expect(scenario) { it.window.decorView.hasWindowFocus() && !sheet.isAdded }
                    instrument.sendStatus(2, Bundle().apply {
                        putString("sheetFontScale", "1.5")
                        putString("sheetTouchExploration", touchExploration.toString())
                    })
                } finally {
                    scenario.onActivity {
                        if (sheet.isAdded) sheet.dismissNow()
                        it.resources.updateConfiguration(originalConfiguration, originalMetrics)
                    }
                }
            }
        } finally {
            automation.serviceInfo = originalServiceInfo
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 30)
    @Suppress("DEPRECATION") // Apply a test-only large-font configuration.
    fun shortSourceSheetShowsBothWrappedActionsAboveSystemGesturesAndSupportsUp() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instrument.targetContext, SettingsActivity::class.java)
        val folder = "10 Things I Hate About You (1999) · 很長的電影資料夾名稱與第二行測試"
        val first = "選擇存放影片的資料夾，或重新選擇目前已加入的目錄"
        val sheetTitle = "影視目錄"
        launchFixtureActivity(SettingsActivity::class.java, intent).use { scenario ->
            val original = scenario.onActivity { Configuration(it.resources.configuration) }
            val metrics = scenario.onActivity { DisplayMetrics().apply { setTo(it.resources.displayMetrics) } }
            var opened = 0
            for (fontScale in listOf(1f, 1.5f)) {
                val entries = listOf(Choice(first, Symbol.Plus, opensSubmenu = true) { error("Wrong action") },
                    Choice(folder, Symbol.Folder, detail = "1 部影片", opensSubmenu = true) { opened++ })
                var sheet = CloudActionSheet().apply {
                    heading = if (fontScale > 1f) "影視庫" else sheetTitle
                    actions = if (fontScale > 1f) listOf(Choice(sheetTitle, Symbol.Folder, submenu = { entries })) else entries
                }
                try {
                    scenario.onActivity { activity ->
                        activity.resources.updateConfiguration(Configuration(original).apply { this.fontScale = fontScale }, metrics)
                        sheet.showNow(activity.supportFragmentManager, CloudActionSheet.TAG)
                        if (fontScale > 1f) {
                            val list = checkNotNull(sheet.view?.findViewById<ListView>(R.id.cloud_sheet_actions))
                            assertTrue(list.performItemClick(list, 0, list.adapter.getItemId(0)))
                            sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
                        }
                    }
                    expect(scenario) {
                        val dialog = sheet.dialog as? BottomSheetDialog ?: return@expect false
                        val list = sheet.view?.findViewById<ListView>(R.id.cloud_sheet_actions) ?: return@expect false
                        dialog.window?.decorView?.hasWindowFocus() == true &&
                            dialog.behavior.state == BottomSheetBehavior.STATE_EXPANDED && list.childCount == 2
                    }
                    scenario.onActivity { activity ->
                        val dialog = checkNotNull(sheet.dialog as? BottomSheetDialog)
                        val content = checkNotNull(sheet.view)
                        val title = content.findViewById<TextView>(R.id.cloud_sheet_title)
                        val list = content.findViewById<ListView>(R.id.cloud_sheet_actions)
                        val handle = content.findViewById<BottomSheetDragHandleView>(R.id.cloud_sheet_drag_handle)
                        val up = content.findViewById<View>(R.id.cloud_sheet_up)
                        val panel = checkNotNull(dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet))
                        val decor = checkNotNull(dialog.window).decorView
                        assertEquals(fontScale, list.resources.configuration.fontScale, 0f)
                        assertEquals(sheetTitle, title.text)
                        assertTrue(handle.isShown && handle.drawable != null && dialog.behavior.isDraggable)
                        val last = list.getChildAt(list.childCount - 1)
                        assertTrue("At font scale $fontScale, last row ends at ${last.bottom} and list ends at ${list.height}",
                            !list.canScrollVertically(1))
                        assertTrue(panel.width <= activity.resources.getDimensionPixelSize(R.dimen.cloud_sheet_max_width))
                        val safe = ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.systemBars() or
                            WindowInsetsCompat.Type.displayCutout())
                        val edge = activity.resources.getDimensionPixelSize(R.dimen.cloud_sheet_edge_inset)
                        if (decor.width < activity.dp(560)) {
                            val expected = decor.width - maxOf(edge, safe?.left ?: 0) - maxOf(edge, safe?.right ?: 0)
                            assertEquals("The panel should fill the narrow window inside its edge spacing", expected, panel.width)
                        }
                        assertTextFullyVisible(title, dialog)
                        for (index in 0 until list.childCount) {
                            val action = list.getChildAt(index) as TextView
                            val layout = checkNotNull(action.layout)
                            if (fontScale > 1f && panel.width < activity.dp(480)) {
                                assertTrue("Fixture actions must wrap at the larger font size", layout.lineCount > 1)
                            }
                            assertEquals(action.text.length, layout.getLineEnd(layout.lineCount - 1))
                            assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                            assertTextFullyVisible(action, dialog)
                        }
                        instrument.sendStatus(2, Bundle().apply {
                            putString("shortSheetFont", fontScale.toString())
                            putString("shortSheetPanel", Rect().apply { panel.getGlobalVisibleRect(this) }.toShortString())
                            putString("shortSheetBottomText", Rect().apply { list.getChildAt(1).getGlobalVisibleRect(this) }.toShortString())
                        })
                        if (fontScale > 1f) {
                            assertTrue(up.isShown && up.performClick())
                            sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
                            assertEquals("影視庫", sheet.heading)
                            assertTrue(sheet.requireDialog().isShowing)
                            sheet.dismissNow()
                        }
                        else {
                            assertTrue(!up.isShown)
                            assertTrue(list.performItemClick(list.getChildAt(1), 1, list.adapter.getItemId(1)))
                        }
                    }
                    expect(scenario) { !sheet.isAdded && it.window.decorView.hasWindowFocus() }
                } finally {
                    scenario.onActivity {
                        if (sheet.isAdded) sheet.dismissNow()
                        it.resources.updateConfiguration(original, metrics)
                    }
                }
            }
            assertEquals(1, opened)
        }
    }

    private fun assertTextFullyVisible(text: TextView, dialog: BottomSheetDialog) {
        val layout = checkNotNull(text.layout)
        val visible = Rect()
        val origin = Point()
        assertTrue("No visible rectangle for ${text.text}", text.getGlobalVisibleRect(visible, origin))
        val linesTop = origin.y + text.totalPaddingTop + layout.getLineTop(0)
        val linesBottom = origin.y + text.totalPaddingTop + layout.getLineBottom(layout.lineCount - 1)
        assertTrue("First line is clipped for ${text.text}", linesTop >= visible.top)
        assertTrue("Last text line ends at $linesBottom, beyond ${visible.bottom} for ${text.text}", linesBottom <= visible.bottom)
        val decor = checkNotNull(dialog.window).decorView
        val viewport = Rect()
        check(decor.getGlobalVisibleRect(viewport))
        val bottomSafe = ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.navigationBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.mandatorySystemGestures())?.bottom ?: 0
        assertTrue("Text extends into the system gesture area for ${text.text}",
            linesBottom <= viewport.bottom - bottomSafe)
    }

    private fun checkAccessibleAction(automation: UiAutomation, display: Int, label: String, touchExploration: Boolean) {
        val node = awaitNode(automation, display, label) { it.isVisibleToUser }
        if (node.isAccessibilityFocused) return
        val focus = AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS
        assertTrue("Accessibility focus action is missing from $label", focus in node.actionList)
        if (touchExploration) {
            assertTrue("Could not move accessibility focus to $label", node.performAction(focus.id))
            awaitNode(automation, display, label) { it.isAccessibilityFocused }
        }
    }

    private fun awaitNode(
        automation: UiAutomation,
        display: Int,
        text: String,
        predicate: (AccessibilityNodeInfo) -> Boolean = { true },
    ): AccessibilityNodeInfo {
        val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val windows = automation.windowsOnAllDisplays[display].orEmpty()
            for (window in windows) {
                val root = window.root ?: continue
                if (root.packageName?.toString() != packageName) continue
                root.findAccessibilityNodeInfosByText(text)
                    .firstOrNull { it.text?.toString() == text && predicate(it) }?.let { return it }
            }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("No matching accessibility node for $text on display $display")
    }

    @Test
    fun cancellingBackRestoresTheViewThatReceivedProgress() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val first = View(instrumentation.targetContext)
            val second = View(instrumentation.targetContext)
            var visible = first
            val callback = object : PreviewBackCallback({ visible }) {
                override fun handleOnBackPressed() = restorePreview(animate = false)
            }
            val event = BackEventCompat(0f, 0f, 0.5f, BackEventCompat.EDGE_LEFT)
            callback.handleOnBackStarted(event)
            assertTrue(first.translationX > 0f)
            visible = second
            callback.handleOnBackProgressed(event)
            callback.handleOnBackCancelled()
            assertEquals(0f, first.translationX, 0f)
            assertEquals(1f, first.scaleX, 0f)
            assertEquals(0f, second.translationX, 0f)
        }
    }

    @Test
    fun nestedSheetCancellationReturnsOneLevelAndSelectionClosesTheMenu() {
        var selected = 0
        val testContext = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(testContext, SettingsActivity::class.java)
        launchFixtureActivity(SettingsActivity::class.java, intent).use { scenario ->
            val sheet = CloudActionSheet().apply {
                heading = "View options"
                actions = listOf(Choice("Sort", Symbol.Sort, submenu = {
                    listOf(Choice("Name", Symbol.FileName) { selected++ })
                }))
            }
            fun current(activity: SettingsActivity) =
                activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
            fun chooseFirst(activity: SettingsActivity) {
                val list = checkNotNull(current(activity)).requireView().findViewById<ListView>(R.id.cloud_sheet_actions)
                assertTrue(list.performItemClick(list, 0, list.adapter.getItemId(0)))
            }
            scenario.onActivity { activity ->
                sheet.showNow(activity.supportFragmentManager, CloudActionSheet.TAG)
                chooseFirst(activity)
                val child = checkNotNull(current(activity))
                assertEquals("Sort", child.heading)
                child.requireDialog().cancel()
            }
            expect(scenario) { current(it)?.heading == "View options" && current(it)?.dialog?.isShowing == true }
            scenario.onActivity {
                assertEquals(0, selected)
                chooseFirst(it)
                chooseFirst(it)
                assertEquals(1, selected)
            }
            expect(scenario) { current(it) == null && it.window.decorView.hasWindowFocus() }
        }
    }

    @Test
    fun cloudAddOpensTheOneUiActionSheet() {
        val testContext = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(testContext, MainActivity::class.java)
        val gateway = object : Gateway {
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
                "init" -> true
                "files" -> JSONArray()
                else -> error("Unexpected fixture operation: $operation")
            }
        }
        launchFixtureActivity(MainActivity::class.java, intent).use { scenario ->
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity, viewModelFactory {
                    initializer { CloudModel(activity.application, gateway) }
                })["sheet-fixture", CloudModel::class.java]
                activity.showFixture(model)
            }
            expect(scenario) { addButton(it) != null }
            scenario.onActivity { assertTrue(checkNotNull(addButton(it)).performClick()) }

            expect(scenario) {
                val sheet = it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
                sheet?.dialog?.isShowing == true
            }
            scenario.onActivity {
                val sheet = it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
                checkNotNull(sheet.dialog).cancel()
            }
            expect(scenario) {
                it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) == null &&
                    it.window.decorView.hasWindowFocus()
            }
            scenario.onActivity { assertTrue(checkNotNull(addButton(it)).performClick()) }

            expect(scenario) { activity ->
                val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
                    ?: return@expect false
                val content = sheet.view ?: return@expect false
                val window = sheet.dialog?.window?.decorView ?: return@expect false
                content.findViewById<BottomSheetDragHandleView>(R.id.cloud_sheet_drag_handle).isShown &&
                    content.findViewById<ListView>(R.id.cloud_sheet_actions).childCount > 0 &&
                    window.width > 0 && window.height > 0
            }
            val window = scenario.onActivity { activity ->
                val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
                val content = checkNotNull(sheet.view)
                val title = content.findViewById<TextView>(R.id.cloud_sheet_title)
                assertEquals(activity.getString(R.string.ui_add_to, activity.getString(R.string.ui_cloud_drive)), title.text.toString())
                assertEquals(title.text, ViewCompat.getAccessibilityPaneTitle(content))
                val frame = content.rootView
                val panel = frame.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                val minimumInset = activity.resources.getDimensionPixelSize(R.dimen.cloud_sheet_edge_inset)
                val leftInset = positionInWindow(panel) - positionInWindow(frame)
                val rightInset = frame.width - leftInset - panel.width
                assertTrue("Sheet left inset was $leftInset px", leftInset >= minimumInset)
                assertTrue("Sheet right inset was $rightInset px", rightInset >= minimumInset)
                val choices = content.findViewById<ListView>(R.id.cloud_sheet_actions)
                assertEquals(
                    listOf(R.string.ui_new_folder, R.string.ui_upload_files, R.string.ui_upload_folder,
                        R.string.ui_new_cloud_download, R.string.ui_open_share, R.string.resource_torrent_preview,
                        R.string.resource_local_zip).map(activity::getString),
                    List(choices.count) { (choices.adapter.getItem(it) as Choice).title },
                )
                for (index in 0 until choices.count) {
                    val row = choices.adapter.getView(index, null, choices) as TextView
                    assertTrue(row.compoundDrawablesRelative[0] != null)
                    assertTrue(row.minimumHeight >= activity.controlTouchSize)
                    val listMargins = choices.layoutParams as ViewGroup.MarginLayoutParams
                    assertEquals(title.paddingStart, listMargins.marginStart + row.paddingStart)
                    assertEquals(title.paddingEnd, listMargins.marginEnd + row.paddingEnd)
                }
                checkNotNull(sheet.dialog?.window)
            }
            SystemClock.sleep(300)
            capture(scenario, window, File(testContext.cacheDir, "oneui-add-sheet.png"))
            scenario.onActivity { activity ->
                val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
                val choices = checkNotNull(sheet.view).findViewById<ListView>(R.id.cloud_sheet_actions)
                assertTrue(choices.performItemClick(choices.getChildAt(0), 0, choices.adapter.getItemId(0)))
            }
            expect(scenario) { activity ->
                activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) == null &&
                    (Build.VERSION.SDK_INT < 29 || WindowInspector.getGlobalWindowViews().any { window ->
                        findView(window) { it is TextInputLayout && it.hint == activity.getString(R.string.ui_folder_name) } != null
                    })
            }
        }
    }

    private fun positionInWindow(view: View): Int = IntArray(2).also(view::getLocationInWindow)[0]

    private fun addButton(activity: MainActivity): View? {
        val workspace = activity.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout) ?: return null
        return findView(workspace.toolbar) { it.isShown && it.isClickable && it.contentDescription == activity.getString(R.string.ui_add) }
    }

    private fun findView(view: View, matches: (View) -> Boolean): View? {
        if (matches(view)) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findView(view.getChildAt(index), matches)?.let { return it }
        }
        return null
    }

    private fun <T : Activity> expect(scenario: FixtureActivity<T>, ready: (T) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            if (scenario.onActivity(ready)) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("One UI add sheet state did not render")
    }

    private fun capture(scenario: FixtureActivity<MainActivity>, window: Window, target: File) {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val physicalId = InstrumentationRegistry.getArguments().getString("captureDisplayId")?.toULongOrNull()
        val automation = instrument.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val screen = physicalId?.let { id ->
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("screencap -p -d $id"))
                .use(BitmapFactory::decodeStream)
        }
        val screenshot = screen ?: if (Build.VERSION.SDK_INT >= 34) automation.takeScreenshot(window) else null
        val bitmap = screenshot ?: scenario.onActivity {
            val view = window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        try {
            target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
    }
}
