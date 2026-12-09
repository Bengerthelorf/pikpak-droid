package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class TreeExportTest {
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private val tree = Uri.parse("content://transfer.fixture/tree/root")
    private val rootUri get() = Uri.parse("content://transfer.fixture/tree/root/document/root")
    private val source = mapOf("first" to "first", "second" to "second", "last" to "last")
    private val roots get() = listOf(CloudFile("folder", "Archive", true), file("last", "extra.txt"))

    @Test fun treeJournalAdoptsCommittedOutputRatherThanWritingItTwice() {
        val directory = temporary()
        try {
            seed(directory)
            resume(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun treeJournalResumesInANewAppProcess() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("treeRestartPhase")
        assumeTrue(phase == "seed" || phase == "reopen")
        val id = UUID.fromString(args.getString("treeRestartId")).toString()
        val directory = File(context.cacheDir, "tree-restart-$id")
        val seed = phase == "seed"
        var keep = false
        try {
            if (seed) {
                check(directory.mkdir())
                seed(directory)
                File(directory, "pid").writeText(Process.myPid().toString())
                keep = true
            } else {
                assertTrue(File(directory, "pid").readText().toInt() != Process.myPid())
                resume(directory)
            }
            instrument.sendStatus(0, Bundle().apply { putString("treeProcess", phase + ":" + Process.myPid()) })
        } finally {
            if (!keep) directory.deleteRecursively()
        }
    }

    @Test fun noSpaceKeepsTheStageAndChangedOutputBlocksFurtherWrites() {
        val directory = temporary()
        try {
            val fixture = Targets(File(directory, "targets"))
            fixture.truncateOnClose = "extra.txt"
            val store = store(directory)
            val record = checkNotNull(store.create("account-a", listOf(file("last", "extra.txt")), tree, tree = true))
            val stage = store.staging(record)
            val first = runCatching { worker(record, stage, fixture, mutableListOf()).run(TransferControl()) {} }
            assertTrue(first.exceptionOrNull()?.isOutOfTransferSpace() == true)
            assertEquals("la", fixture.read(fixture.uri("1")).use { it.readBytes().decodeToString() })
            assertFalse(TreeDownloadJournal(File(stage, "items")).entries().single().phase == TreeDownloadJournal.Phase.Completed)
            fixture.truncateOnClose = null
            val attempts = mutableListOf<String>()
            fixture.replace("1", "else")
            val mismatch = runCatching { worker(record, stage, fixture, attempts).run(TransferControl()) {} }
            assertTrue(mismatch.exceptionOrNull() is TransferDestinationUnverified)
            assertEquals("else", fixture.read(fixture.uri("1")).use { it.readBytes().decodeToString() })
            fixture.replace("1", "la")
            assertEquals(1, worker(record, stage, fixture, attempts).run(TransferControl()) {})
            assertTrue(attempts.isEmpty())
            assertEquals("last", fixture.read(fixture.uri("1")).use { it.readBytes().decodeToString() })
            assertEquals(1, fixture.children(rootUri).size)
            assertEquals(listOf("1", "1"), fixture.writes())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun seed(directory: File) {
        val store = store(directory)
        val record = checkNotNull(store.create("account-a", roots, tree, tree = true))
        val fixture = Targets(File(directory, "targets"))
        fixture.failOnClose = "same (2).txt"
        val calls = mutableListOf<String>()
        val stage = store.staging(record)
        val result = runCatching { worker(record, stage, fixture, calls).run(TransferControl()) {} }
        assertEquals("Fixture wrote every byte but lost the acknowledgement", result.exceptionOrNull()?.message)
        assertEquals(listOf("files:folder", "download:first", "download:second"), calls)
        assertEquals(listOf("2", "3"), fixture.writes())
        store.release(record, keep = true)
    }

    private fun resume(directory: File) {
        val store = store(directory)
        assertTrue(store.recover("account-b").isEmpty())
        val record = store.recover("account-a").single()
        assertEquals(1, record.completed)
        assertTrue(record.writing)
        val fixture = Targets(File(directory, "targets"))
        val calls = mutableListOf<String>()
        val count = worker(record.transfer, store.staging(record.transfer), fixture, calls).run(TransferControl()) {}
        assertEquals(3, count)
        assertEquals(listOf("download:last"), calls)
        assertEquals(listOf("2", "3", "4"), fixture.writes())
        assertEquals(listOf("same.txt", "same (2).txt"), fixture.children(fixture.uri("1")).map(DocumentRow::name))
        assertEquals(listOf("Archive", "extra.txt"), fixture.children(rootUri).map(DocumentRow::name))
        assertEquals("second", fixture.read(fixture.uri("3")).use { it.readBytes().decodeToString() })
        assertEquals(setOf("first", "second", "last"), store.outputs("account-a", record.transfer.id).map(TransferOutput::fileId).toSet())
        store.finished(record.transfer)
        store.release(record.transfer, keep = false)
    }

    private fun worker(record: DurableDownload, stage: File, targets: TreeDocuments, calls: MutableList<String>): DurableTreeExport {
        val gateway = object : Gateway {
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any {
                check(operation == "files" && args.toMap()["parent"] == "folder")
                calls += "files:folder"
                return JSONArray(listOf("first", "second").map { id ->
                    JSONObject().put("id", id).put("name", "same.txt").put("kind", "drive#file")
                        .put("size", source.getValue(id).length)
                })
            }

            override fun transfer(operation: String, control: TransferControl, progress: TransferProgress, vararg args: Pair<String, Any?>) {
                check(operation == "download")
                val values = args.toMap()
                val id = values["id"] as String
                calls += "download:$id"
                File(values["path"] as String).writeText(source.getValue(id))
            }
        }
        return DurableTreeExport(record, stage, targets, gateway, DownloadStorage(context)) { input, output, control, _, _ ->
            control.checkpoint()
            input.copyTo(output)
        }
    }

    private fun file(id: String, name: String) = CloudFile(id, name, false, bytes = source.getValue(id).length.toLong())

    private fun temporary() = File(context.cacheDir, "tree-fixture-" + UUID.randomUUID()).apply { check(mkdir()) }

    private fun store(directory: File): DurableDownloads {
        val grant = File(directory, "grant")
        return DurableDownloads(File(directory, "journals"), object : DownloadWriteGrants {
            override fun isDocument(uri: Uri) = false
            override fun isTree(uri: Uri) = uri == tree
            override fun hasWrite(uri: Uri) = persisted(uri) and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0
            override fun takeWrite(uri: Uri) = take(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            override fun releaseWrite(uri: Uri) = release(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            override fun persisted(uri: Uri) = grant.takeIf(File::exists)?.readText()?.toInt() ?: 0
            override fun take(uri: Uri, flags: Int) = grant.writeText((persisted(uri) or flags).toString())
            override fun release(uri: Uri, flags: Int) = grant.writeText((persisted(uri) and flags.inv()).toString())
        })
    }

    private inner class Targets(private val directory: File) : TreeDocuments {
        var failOnClose: String? = null
        var truncateOnClose: String? = null
        init { check(directory.isDirectory || directory.mkdir()) }
        private fun metadata() = directory.listFiles().orEmpty().filter { it.extension == "json" }
            .sortedBy { it.nameWithoutExtension.toInt() }.map { JSONObject(it.readText()) }

        fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        fun writes() = File(directory, "writes").takeIf(File::exists)?.readLines().orEmpty()
        fun replace(id: String, value: String) = fileFor(id).writeText(value)
        private fun fileFor(id: String) = File(directory, id + ".bin")

        override fun children(parent: Uri): List<DocumentRow> = metadata().filter {
            it.getString("parent") == DocumentsContract.getDocumentId(parent)
        }.map { row ->
            val id = row.getString("id")
            DocumentRow(id, row.getString("name"), row.getString("mime"), fileFor(id).length())
        }

        override fun create(parent: Uri, mime: String, name: String): Uri {
            val id = (metadata().size + 1).toString()
            File(directory, "$id.json").writeText(JSONObject().put("id", id)
                .put("parent", DocumentsContract.getDocumentId(parent)).put("name", name).put("mime", mime).toString())
            return uri(id)
        }

        override fun read(uri: Uri): InputStream {
            val file = fileFor(DocumentsContract.getDocumentId(uri))
            return if (file.isFile) file.inputStream() else ByteArrayInputStream(ByteArray(0))
        }

        override fun write(uri: Uri): OutputStream {
            val id = DocumentsContract.getDocumentId(uri)
            val name = metadata().single { it.getString("id") == id }.getString("name")
            File(directory, "writes").appendText(id + "\n")
            val file = fileFor(id)
            val sink = file.outputStream()
            return object : OutputStream() {
                override fun write(value: Int) = sink.write(value)
                override fun write(bytes: ByteArray, offset: Int, length: Int) = sink.write(bytes, offset, length)
                override fun close() {
                    sink.close()
                    if (name == truncateOnClose) {
                        file.writeBytes(file.readBytes().take(2).toByteArray())
                        throw IOException("ENOSPC")
                    }
                    if (name == failOnClose) throw IOException("Fixture wrote every byte but lost the acknowledgement")
                }
            }
        }
    }
}
