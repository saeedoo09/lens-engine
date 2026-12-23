package com.example.ui

import android.webkit.JavascriptInterface

/**
 * JavaScript bridge exposed to lens-trainer.html as `window.Android`.
 */
class TrainerBridge(
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onUiReady()
        fun onPickEngine()
        fun onPickMissingFile(exactName: String)
        fun onSelectEdition(edition: String)
        fun onPickChats()
        fun onRemoveChatFile(fileId: Long)
        fun onClearImportedData()
        fun onStartProcessing()
        fun onStartTraining(dryRun: Boolean)
        fun onCancelTraining()
        fun onCancelWork()
        fun onRestoreBackup()
        fun onExportEngine()
        fun onTryEngine()
        fun onSetOption(key: String, value: Boolean)
        fun onSetLang(lang: String)
        fun onSetTheme(theme: String)
        fun onSetScreen(screen: String, canGoBack: Boolean)
        fun onHaptic()
    }

    @JavascriptInterface fun uiReady() = callbacks.onUiReady()
    @JavascriptInterface fun pickEngine() = callbacks.onPickEngine()
    @JavascriptInterface fun pickMissingFile(exactName: String) = callbacks.onPickMissingFile(exactName)
    @JavascriptInterface fun selectEdition(edition: String) = callbacks.onSelectEdition(edition)
    @JavascriptInterface fun pickChats() = callbacks.onPickChats()
    @JavascriptInterface fun removeChatFile(fileId: Double) = callbacks.onRemoveChatFile(fileId.toLong())
    @JavascriptInterface fun clearImportedData() = callbacks.onClearImportedData()
    @JavascriptInterface fun startProcessing() = callbacks.onStartProcessing()
    @JavascriptInterface fun startTraining(dryRun: Boolean) = callbacks.onStartTraining(dryRun)
    @JavascriptInterface fun cancelTraining() = callbacks.onCancelTraining()
    @JavascriptInterface fun cancelWork() = callbacks.onCancelWork()
    @JavascriptInterface fun restoreBackup() = callbacks.onRestoreBackup()
    @JavascriptInterface fun exportEngine() = callbacks.onExportEngine()
    @JavascriptInterface fun tryEngine() = callbacks.onTryEngine()
    @JavascriptInterface fun setOption(key: String, value: Boolean) = callbacks.onSetOption(key, value)
    @JavascriptInterface fun setLang(lang: String) = callbacks.onSetLang(lang)
    @JavascriptInterface fun setTheme(theme: String) = callbacks.onSetTheme(theme)
    @JavascriptInterface fun setScreen(screen: String, canGoBack: Boolean) = callbacks.onSetScreen(screen, canGoBack)
    @JavascriptInterface fun haptic() = callbacks.onHaptic()
}
