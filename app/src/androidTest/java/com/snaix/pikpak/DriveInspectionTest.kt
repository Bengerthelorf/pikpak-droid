package com.snaix.pikpak

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.SystemClock
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.view.ViewCompat
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class DriveInspectionTest {
    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun destinationPickerRetriesFailedReadAndBackReturnsToParent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val reads = AtomicInteger()
        var selected: Folder? = null
        launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { scenario ->
            val dialog = scenario.onActivity { activity ->
                CloudFolderPicker(activity, activity.getString(R.string.ui_upload_to_picker),
                    CloudFolderSelection.Destination(activity.getString(R.string.ui_select), setOf("excluded")) { selected = it },
                    readFolder = { id ->
                        when (id) {
                            "" -> listOf(CloudFile("parent", "Gallery", true), CloudFile("excluded", "Excluded", true))
                            "parent" -> {
                                if (reads.incrementAndGet() == 1) throw IllegalStateException()
                                listOf(CloudFile("child", "Album", true))
                            }
                            else -> emptyList()
                        }
                    },
                ).dialog.also(AlertDialog::show)
            }
            val action = scenario.onActivity { dialog.getButton(AlertDialog.BUTTON_POSITIVE) }
            fun enter(name: String) = scenario.onActivity {
                val list = dialog.listView
                val index = (0 until list.count).first { (list.getItemAtPosition(it) as? CloudFile)?.name == name }
                assertTrue(list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, list.adapter.getItemId(index)))
            }
            expect(scenario) { windowText("Gallery") != null && action.isEnabled }
            scenario.onActivity { assertNull(windowText("Excluded")) }
            enter("Gallery")
            expect(scenario) { windowText(it.getString(R.string.ui_load_failed)) != null }
            scenario.onActivity {
                assertEquals(it.getString(R.string.ui_retry), action.text.toString())
                assertTrue(action.performClick())
                assertNull(selected)
            }
            expect(scenario) { windowText("Album") != null && action.isEnabled }
            enter("Album")
            expect(scenario) { windowText(it.getString(R.string.ui_no_child_folders)) != null && action.isEnabled }
            scenario.onActivity { dialog.onBackPressedDispatcher.onBackPressed() }
            expect(scenario) { dialog.isShowing && windowText("Album") != null && action.isEnabled }
            scenario.onActivity { assertTrue(action.performClick()) }
            assertEquals(Folder("parent", "Gallery"), selected)
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun iconViewGroupsFilesAndOpensTheFolderCoverPicker() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = WorkspaceFixtureApplication(context)
        val history = TransferHistory(fixture)
        val coverFolder = "cover-fixture-${UUID.randomUUID()}"
        val coverChild = "cover-child-fixture-${UUID.randomUUID()}"
        val deepFolder = "cover-grandchild"
        val emptyFolder = "empty-fixture-${UUID.randomUUID()}"
        val older = "2025-01-10T11:00:00Z"
        val newer = "2025-04-20T11:00:00Z"
        val parentLookups = AtomicInteger()
        fun entry(id: String, name: String, kind: String = "drive#file", date: String = older, thumbnail: Boolean = true) =
            JSONObject().put("id", id).put("name", name).put("kind", kind).put("created_time", date)
                .put("modified_time", date).apply {
                    if (thumbnail) put("thumbnail_link", "https://fixture.example/$id.png")
                }
        val gateway = object : Gateway {
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                "init" -> true
                "info" -> {
                    parentLookups.incrementAndGet()
                    val parent = when (args.toMap()["id"]) {
                        deepFolder -> coverChild
                        coverChild -> coverFolder
                        else -> error("Unexpected folder ancestry lookup")
                    }
                    JSONObject().put("parent_id", parent)
                }
                "files" -> when (args.toMap()["parent"]) {
                    coverFolder -> JSONArray().put(entry("old", "原始封面.jpg")).put(entry("new", "新封面.jpg", date = newer))
                        .put(entry(coverChild, "子文件夹封面", "drive#folder"))
                    coverChild -> JSONArray().put(entry(deepFolder, "更深的目录", "drive#folder"))
                    deepFolder -> JSONArray().put(entry("deep-photo", "具体的图片.jpg", thumbnail = false))
                        .put(entry("fourth-photo", "第四张图片.png"))
                    emptyFolder -> JSONArray()
                    else -> JSONArray().put(entry(coverFolder, "封面测试文件夹", "drive#folder"))
                        .put(entry(emptyFolder, "空目录", "drive#folder"))
                        .put(entry("media", "视频.mp4", date = newer)).put(entry("audio", "音频.mp3"))
                }
                else -> error("Unexpected drive fixture operation: $operation")
            }
        }
        val deepPreview = AtomicInteger()
        val preview = CloudPreviews(fetchImage = { uri, _, _ ->
            val color = if (uri.lastPathSegment == "old.png") 0xffc27362 else 0xff397eac
            if (uri.lastPathSegment == "deep-photo.png") deepPreview.incrementAndGet()
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color.toInt()) }
        }) { id -> if (id == "deep-photo") JSONObject().put("thumbnail", "https://fixture.example/deep-photo.png") else null }
        try {
            val coverPrefs = fixture.getSharedPreferences("folder_covers", Context.MODE_PRIVATE)
            val coverKey = digestKey("local-session", coverFolder)
            coverPrefs.edit().putString(coverKey, "[\"old\"]").commit()
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { scenario ->
                val model = scenario.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(fixture, gateway, preview, history) }
                    })["drive-inspection", CloudModel::class.java].also {
                        it.applyPresentation(DrivePresentation())
                        activity.showFixture(it)
                    }
                }
                expect(scenario) { model.entries.size == 4 && !model.loading }
                scenario.onActivity {
                    val byCreated = DrivePresentation(sort = FileSort.Created, grouping = DriveGrouping.Created)
                    assertEquals("media", byCreated.sorted(model.entries, "").first().id)
                    assertEquals(listOf("2025年4月", "2025年1月"),
                        byCreated.sections(model.entries, locale = Locale.SIMPLIFIED_CHINESE).map(DriveSection::label))
                }
                openViewOptions(scenario)
                expect(scenario) { choiceList(it)?.let { list -> list.childCount > 0 } == true }
                scenario.onActivity { activity ->
                    val list = checkNotNull(choiceList(activity))
                    assertEquals(4, list.count)
                    for (index in 0..2) {
                        val choice = list.adapter.getItem(index) as Choice
                        val indicators = choiceText(list, index).compoundDrawablesRelative
                        assertTrue(choice.opensSubmenu)
                        assertNotNull(indicators[0])
                        assertNotNull(indicators[2])
                    }
                    val order = list.adapter.getItem(3) as Choice
                    assertEquals(appString(R.string.ui_sort_order), order.title)
                    assertEquals(Symbol.SortUp, order.icon)
                    assertTrue(order.separated)
                    assertNull(choiceText(list, 3).compoundDrawablesRelative[2])
                }
                tapChoice(scenario, appString(R.string.ui_sort_order))
                expect(scenario) { model.presentation.descending && choiceList(it) == null }
                openViewOptions(scenario)
                expect(scenario) { choiceList(it)?.let { list -> list.childCount > 0 } == true }
                scenario.onActivity { activity ->
                    val order = checkNotNull(choiceList(activity)).adapter.getItem(3) as Choice
                    assertEquals(Symbol.SortDown, order.icon)
                    assertEquals(appString(R.string.ui_descending), order.detail)
                }
                tapChoice(scenario, appString(R.string.ui_view))
                expect(scenario) { choiceList(it)?.let { list -> list.count == 2 && list.childCount > 0 } == true }
                scenario.onActivity { activity ->
                    val options = checkNotNull(choiceList(activity))
                    assertEquals(Symbol.ListView, (options.adapter.getItem(0) as Choice).icon)
                    assertEquals(Symbol.GridView, (options.adapter.getItem(1) as Choice).icon)
                    assertNotNull(choiceText(options, 0).compoundDrawablesRelative[0])
                    assertNotNull(choiceText(options, 0).compoundDrawablesRelative[2])
                    assertNotNull(choiceText(options, 1).compoundDrawablesRelative[0])
                    assertNull(choiceText(options, 1).compoundDrawablesRelative[2])
                }
                tapChoice(scenario, appString(R.string.ui_icon_view))
                expect(scenario) { it.findViewById<RecyclerView>(R.id.workspace_list).layoutManager is GridLayoutManager }
                openViewOptions(scenario)
                tapChoice(scenario, appString(R.string.ui_group_by))
                expect(scenario) { choiceList(it)?.count == DriveGrouping.entries.size }
                scenario.onActivity { activity ->
                    val options = checkNotNull(choiceList(activity))
                    val icons = (0 until options.count).map { (options.adapter.getItem(it) as Choice).icon }
                    assertEquals(DriveGrouping.entries.size, icons.distinct().size)
                }
                tapChoice(scenario, DriveGrouping.Kind.label)
                expect(scenario) {
                    model.presentation.grouping == DriveGrouping.Kind && text(it.window.decorView, FileCategory.Folder.label) != null
                }
                expect(scenario) {
                    val tile = text(it.window.decorView, "封面测试文件夹")?.parent as? ViewGroup
                    val cover = tile?.findViewWithTag<ImageView>("drive-folder-cover")
                    cover?.isShown == true && cover.drawable != null
                }
                scenario.onActivity {
                    it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).setExpanded(false, false)
                }
                scenario.onActivity {
                    val root = it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout)
                    val heading = checkNotNull(text(root, FileCategory.Folder.label))
                    assertEquals(heading.context.themeColor(android.R.attr.textColorPrimary), heading.currentTextColor)
                    val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    try {
                        root.draw(Canvas(bitmap))
                        File(context.cacheDir, "drive-inspection-grid.png").outputStream().use { output ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                fun openCoverPicker() {
                    scenario.onActivity { activity ->
                        val folder = checkNotNull(text(activity.window.decorView, "封面测试文件夹"))
                        assertTrue(generateSequence(folder as View) { it.parent as? View }.first(View::isLongClickable).performLongClick())
                    }
                    tapChoice(scenario, appString(R.string.ui_choose_folder_cover))
                }
                val selectedFolder = scenario.onActivity { model.entries.first { it.id == coverFolder } }
                openCoverPicker()
                expect(scenario) { coverCheck("原始封面.jpg")?.isChecked == true && coverCheck("子文件夹封面")?.isChecked == false }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val legacy = checkNotNull(coverCheck("原始封面.jpg"))
                    val child = checkNotNull(coverCheck("子文件夹封面"))
                    val dialog = WindowInspector.getGlobalWindowViews().first { root -> root.allViews.any { view -> view === legacy } }
                    val bitmap = Bitmap.createBitmap(dialog.width, dialog.height, Bitmap.Config.ARGB_8888)
                    try {
                        dialog.draw(Canvas(bitmap))
                        File(context.cacheDir, "folder-cover-picker.png").outputStream().use { output ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                    assertEquals(it.dp(48), legacy.width)
                    assertEquals("Checkboxes must share a column. ${viewWidths(legacy)} / ${viewWidths(child)}",
                        checkOnScreen(legacy), checkOnScreen(child))
                }
                fun containsSelection(name: String) = coverCheck(name)?.let { check ->
                    !check.isChecked && ViewCompat.getStateDescription(check) == appString(R.string.ui_cover_selected_descendants)
                } == true
                scenario.onActivity {
                    clickCoverRow("新封面.jpg")
                    assertTrue(checkNotNull(coverCheck("子文件夹封面")).performClick())
                }
                expect(scenario) {
                    coverCheck("子文件夹封面")?.isChecked == true &&
                        windowText(it.getString(R.string.ui_cover_selection_count, FolderCovers.LIMIT, 3)) != null
                }
                scenario.onActivity { clickCoverRow("子文件夹封面") }
                expect(scenario) { coverCheck("更深的目录")?.isChecked == false }
                scenario.onActivity { assertTrue(checkNotNull(coverCheck("更深的目录")).performClick()) }
                expect(scenario) { coverCheck("更深的目录")?.isChecked == true }
                scenario.onActivity { coverUp(it) }
                expect(scenario) { containsSelection("子文件夹封面") }
                scenario.onActivity { clickCoverRow("子文件夹封面") }
                expect(scenario) { coverCheck("更深的目录")?.isChecked == true }
                scenario.onActivity { clickCoverRow("更深的目录") }
                expect(scenario) { coverCheck("具体的图片.jpg")?.isChecked == false }
                scenario.onActivity { assertTrue(checkNotNull(coverCheck("具体的图片.jpg")).performClick()) }
                expect(scenario) { coverCheck("具体的图片.jpg")?.isChecked == true }
                scenario.onActivity {
                    val fourth = checkNotNull(coverCheck("第四张图片.png"))
                    assertTrue(fourth.performClick())
                    assertTrue("The fourth item stays unselected", !fourth.isChecked)
                    coverUp(it)
                }
                expect(scenario) { containsSelection("更深的目录") }
                scenario.onActivity { coverUp(it) }
                expect(scenario) {
                    coverCheck("原始封面.jpg")?.isChecked == true && coverCheck("新封面.jpg")?.isChecked == true &&
                        containsSelection("子文件夹封面") &&
                        windowText(it.getString(R.string.ui_cover_selection_count, FolderCovers.LIMIT, 3)) != null
                }
                scenario.onActivity {
                    assertTrue(checkNotNull(windowText(it.getString(R.string.ui_save_cover))).performClick())
                    assertEquals(DriveView.Icons, DrivePresentation.load(fixture.appearancePreferences()).view)
                }
                val choices = listOf("old" to null, "new" to null, "deep-photo" to deepFolder)
                expect(scenario) { model.folderCovers.selection(selectedFolder).map { it.id to it.parentId } == choices }
                val request = scenario.onActivity { model.folderCover(selectedFolder) }
                assertEquals(listOf(coverChild, deepFolder), request.selection.last().parentPath)
                assertNotNull(runBlocking { model.folderCovers.load(request) })
                assertTrue("The selected image can fetch a preview even without a listing thumbnail", deepPreview.get() > 0)
                openCoverPicker()
                expect(scenario) { containsSelection("子文件夹封面") }
                scenario.onActivity { assertTrue(checkNotNull(windowText(it.getString(R.string.ui_cancel))).performClick()) }
                assertEquals(0, parentLookups.get())

                // 0.1.4 stored nested choices with just their immediate parent.
                val legacyChoices = JSONArray().put("old").put("new")
                    .put(JSONObject().put("id", "deep-photo").put("parent", deepFolder))
                coverPrefs.edit().putString(coverKey, legacyChoices.toString()).commit()
                openCoverPicker()
                expect(scenario) { containsSelection("子文件夹封面") }
                assertEquals(2, parentLookups.get())
                scenario.onActivity { assertTrue(checkNotNull(windowText(it.getString(R.string.ui_cancel))).performClick()) }
                scenario.onActivity { model.applyFolderCover(selectedFolder, emptyList()) }
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun folderOnlyCoversUseBoundedLookAheadAndKeepManualChildOrder() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "child-cover-fixture-").toFile()
        val prefsName = "drive-child-covers-${UUID.randomUUID()}"
        val isolated = object : android.content.ContextWrapper(context) {
            override fun getCacheDir(): File = directory
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        }
        val requests = mutableListOf<String>()
        val lookedUpImages = mutableListOf<String>()
        var account = "test-account"
        var failEmpty = false
        val parent = CloudFile("parent", "父文件夹", folder = true)
        val deep = CloudFile("deep", "A", folder = true)
        val media = CloudFile("media", "B", folder = true)
        val empty = CloudFile("empty", "C", folder = true)
        val grandchild = CloudFile("deep-2", "D", folder = true)
        val descendant = CloudFile("deep-3", "E", folder = true)
        val image = CloudFile("cover", "封面.jpg", folder = false, thumbnail = Uri.parse("https://fixture.example/cover.jpg"))
        val previews = CloudPreviews(fetchImage = { url, _, _ ->
            lookedUpImages += checkNotNull(url.lastPathSegment)
            Bitmap.createBitmap(30, 24, Bitmap.Config.ARGB_8888)
        }) { null }
        fun covers() = FolderCovers(isolated, previews, PreviewDiskCache(isolated) { account }, { account }) { id ->
            requests += id
            when (id) {
                parent.id -> listOf(deep, media, empty)
                deep.id -> listOf(grandchild)
                grandchild.id -> listOf(parent, descendant)
                media.id -> listOf(image)
                empty.id -> if (failEmpty) error("Temporary fixture error") else emptyList()
                else -> error("Unexpected folder cover lookup: $id")
            }
        }
        try {
            val first = covers()
            val automatic = FolderCoverRequest(parent, emptyList(), first.key(parent, emptyList()))
            assertNotNull(first.load(automatic))
            assertEquals(listOf("parent", "deep", "deep-2", "media", "empty"), requests)
            assertEquals(listOf("cover.jpg"), lookedUpImages)

            val selection = listOf(FolderCoverItem(empty.id), FolderCoverItem(media.id))
            first.setSelection(parent, selection)
            val recreated = covers()
            assertEquals(selection, recreated.selection(parent))
            val manual = FolderCoverRequest(parent, selection, recreated.key(parent, selection))
            requests.clear()
            failEmpty = true
            assertNotNull(recreated.load(manual))
            failEmpty = false
            assertNotNull(recreated.load(manual))
            assertEquals(listOf("parent", "empty", "media", "parent", "empty", "media"), requests)
            recreated.invalidate(listOf(manual.key))
            requests.clear()
            assertNotNull(recreated.load(manual))
            assertEquals(listOf("parent", "empty", "media"), requests)

            account = "other-account"
            assertTrue(recreated.selection(parent).isEmpty())
            assertNull(recreated.load(manual))
        } finally {
            context.deleteSharedPreferences(prefsName)
            directory.deleteRecursively()
        }
    }

    @Test
    fun previewDiskCacheSurvivesRecreationAndScopesAccounts() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val location = Files.createTempDirectory(target.cacheDir.toPath(), "drive-cache-fixture-").toFile()
        val prefsName = "drive-cache-${UUID.randomUUID()}"
        val prefs = target.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val isolated = object : android.content.ContextWrapper(target) {
            override fun getCacheDir(): File = location
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        try {
            prefs.edit().putBoolean(APPEARANCE_PREVIEW_CACHE, true).commit()
            var account = "first"
            val key = "fixture-image"
            val bitmap = Bitmap.createBitmap(5, 4, Bitmap.Config.ARGB_8888)
            PreviewDiskCache(isolated) { account }.write(key, bitmap, account)
            val recreated = PreviewDiskCache(isolated) { account }
            assertEquals(5, recreated.read(key, account)?.width)
            account = "second"
            assertNull(recreated.read(key, account))
            recreated.write(key, bitmap, "first")
            assertNull(recreated.read(key, "first"))
            account = "first"
            assertNotNull(recreated.read(key, account))
            prefs.edit().putBoolean(APPEARANCE_PREVIEW_CACHE, false).commit()
            assertNull(recreated.read(key, account))
            assertEquals(1, recreated.usage().entries)
            prefs.edit().putBoolean(APPEARANCE_PREVIEW_CACHE, true).commit()
            assertNotNull(recreated.read(key, account))
            assertEquals(0, recreated.clear().entries)
            assertNull(recreated.read(key, account))
        } finally {
            target.deleteSharedPreferences(prefsName)
            location.deleteRecursively()
        }
    }

    private fun tapChoice(scenario: FixtureActivity<MainActivity>, name: String) {
        expect(scenario) { activity ->
            val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
            val list = sheet?.view?.findViewById<ListView>(R.id.cloud_sheet_actions) ?: return@expect false
            list.childCount > 0 && (0 until list.count).any { (list.adapter.getItem(it) as Choice).title == name }
        }
        scenario.onActivity { activity ->
            val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
            val list = checkNotNull(sheet.view).findViewById<ListView>(R.id.cloud_sheet_actions)
            val index = (0 until list.count).first { (list.adapter.getItem(it) as Choice).title == name }
            assertTrue(list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, list.adapter.getItemId(index)))
        }
    }

    private fun openViewOptions(scenario: FixtureActivity<MainActivity>) {
        expect(scenario) { activity ->
            val toolbar = activity.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout)?.toolbar
                ?: return@expect false
            listOf(R.string.ui_search, R.string.ui_add, R.string.ui_view_options).all { toolbarAction(toolbar, appString(it)) != null }
        }
        scenario.onActivity { activity ->
            val toolbar = activity.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).toolbar
            assertTrue(checkNotNull(toolbarAction(toolbar, appString(R.string.ui_view_options))).performClick())
        }
    }

    private fun clickCoverRow(title: String) {
        val target = checkNotNull(windowText(title))
        assertTrue(generateSequence(target as View) { it.parent as? View }.first(View::isClickable).performClick())
    }

    private fun coverCheck(title: String): AppCompatCheckBox? = windowText(title)?.let { target ->
        generateSequence(target as View) { it.parent as? View }.filterIsInstance<ViewGroup>()
            .firstNotNullOfOrNull { row ->
                row.allViews.filterIsInstance<AppCompatCheckBox>().firstOrNull {
                    it.isShown && it.contentDescription == appString(R.string.ui_select_named_item, title)
                }
            }
    }

    private fun checkOnScreen(check: AppCompatCheckBox): Int {
        val position = IntArray(2)
        check.getLocationOnScreen(position)
        return position[0] + checkNotNull(check.buttonDrawable).bounds.centerX()
    }

    private fun viewWidths(view: View): String = generateSequence(view) { it.parent as? View }.take(5)
        .joinToString(" < ") { "${it.javaClass.simpleName}(left=${it.left},width=${it.width},measured=${it.measuredWidth})" }

    private fun coverUp(activity: MainActivity) {
        val target = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { root ->
            toolbarAction(root, activity.getString(R.string.ui_up_one_level))
        }
        assertTrue(checkNotNull(target).performClick())
    }

    private fun toolbarAction(root: View, title: String): View? {
        if (root.isShown && root.isClickable && root.contentDescription == title) return root
        val group = root as? ViewGroup ?: return null
        return (0 until group.childCount).firstNotNullOfOrNull { toolbarAction(group.getChildAt(it), title) }
    }

    private fun choiceList(activity: MainActivity): ListView? {
        val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
        return sheet?.view?.findViewById(R.id.cloud_sheet_actions)
    }

    private fun choiceText(list: ListView, index: Int): TextView {
        val row = list.getChildAt(index - list.firstVisiblePosition) ?: list.adapter.getView(index, null, list)
        return checkNotNull(row.findViewById(android.R.id.text1))
    }

    private fun windowText(value: String): TextView? = if (Build.VERSION.SDK_INT >= 29) {
        WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { text(it, value) }
    } else null

    private fun text(root: View, value: String): TextView? {
        if (root is TextView && root.isShown && root.text.toString() == value) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            text(root.getChildAt(index), value)?.let { return it }
        }
        return null
    }

    private fun expect(scenario: FixtureActivity<MainActivity>, predicate: (MainActivity) -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + 10_000
        do {
            if (scenario.onActivity(predicate)) return
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < limit)
        error("Drive inspection did not render the expected state")
    }
}
