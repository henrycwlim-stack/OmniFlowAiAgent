package com.omniflow.aiagent.workflow

import android.content.Context
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persists the compiled workflow (keywords, timings, rules) to app-private storage so it survives
 * service restarts. UI trees and screenshots are never written to disk.
 */
object WorkflowStore {
    private const val FILE_NAME = "workflow.json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    fun save(context: Context, targetPackage: String?, steps: List<CompiledWorkflowStep>) {
        runCatching {
            val file = File(context.filesDir, FILE_NAME)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(SavedWorkflow.serializer(), SavedWorkflow(targetPackage, steps)))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    fun load(context: Context): SavedWorkflow = runCatching {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) SavedWorkflow()
        else json.decodeFromString(SavedWorkflow.serializer(), file.readText())
    }.getOrDefault(SavedWorkflow())
}
