package io.github.capsopasme.assistant.idea

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.capsopasme.assistant.memory.Memory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The list of spoken ideas on its own: opened by "全部" on the note card, by the icon's long-press
 * shortcut and from the settings. Only dialogs over a see-through window, and whatever closes the
 * list closes the activity, so nothing stays behind. Reads the database once per showing.
 */
class IdeasActivity : AppCompatActivity() {

    private var dialog: AlertDialog? = null
    private var loading: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showList()
    }

    override fun onDestroy() {
        // dismiss, not cancel: the cancel listeners (back to the list, finish) must not run
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }

    /** tap one to copy or delete it */
    private fun showList() {
        loading?.cancel()
        loading = lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { attempt { IdeaStore.get(applicationContext).all() } }
            if (isFinishing) return@launch
            if (list == null) {
                toast("读取灵感失败")
                finish()
                return@launch
            }
            if (list.isEmpty()) {
                show(
                    builder().setTitle(TITLE)
                        .setMessage("还没有。双击屏幕底部的手势提示线，直接说出来就行（需要状态栏手势模块 v2.4.0）。")
                        .setPositiveButton("好") { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                )
                return@launch
            }
            val items = list.map { "${it.text}\n${whenText(it)}" }.toTypedArray()
            show(
                builder().setTitle("$TITLE（${list.size}）")
                    .setItems(items) { _, which -> showOne(list[which]) }
                    .setPositiveButton("复制全部") { _, _ -> copyAndLeave(IdeaText.export(list)) }
                    .setNeutralButton("全部清空") { _, _ -> confirmClear(list.size) }
                    .setNegativeButton("关闭") { _, _ -> finish() }
                    .setOnCancelListener { finish() }
            )
        }
    }

    private fun showOne(idea: Idea) = show(
        builder().setTitle(whenText(idea))
            .setMessage(idea.text)
            .setPositiveButton("复制") { _, _ -> copyAndLeave(idea.text) }
            .setNegativeButton("删除") { _, _ -> confirmDelete(idea) }
            .setNeutralButton("返回") { _, _ -> showList() }
            .setOnCancelListener { showList() }
    )

    private fun confirmDelete(idea: Idea) = show(
        builder().setMessage("删除这条灵感？无法恢复。")
            .setPositiveButton("删除") { _, _ -> change { it.delete(idea.id) } }
            .setNegativeButton("取消") { _, _ -> showList() }
            .setOnCancelListener { showList() }
    )

    private fun confirmClear(count: Int) = show(
        builder().setMessage("清空全部 $count 条灵感？无法恢复。")
            .setPositiveButton("清空") { _, _ -> change { it.clear() } }
            .setNegativeButton("取消") { _, _ -> showList() }
            .setOnCancelListener { showList() }
    )

    /** a confirmed change to the store, then the list again */
    private fun change(write: (IdeaStore) -> Unit) {
        lifecycleScope.launch {
            // once confirmed it happens, even if the screen is left or rotated meanwhile
            val ok = withContext(NonCancellable + Dispatchers.IO) { attempt { write(IdeaStore.get(applicationContext)) } } != null
            if (!ok) toast("删除失败")
            if (!isFinishing) showList()
        }
    }

    private fun builder() = MaterialAlertDialogBuilder(this)

    private fun show(builder: MaterialAlertDialogBuilder) {
        if (isFinishing || isDestroyed) return
        dialog = builder.show()
    }

    private fun copyAndLeave(text: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("灵感", text))
        toast("已复制")
        finish()
    }

    private fun toast(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()

    private fun whenText(idea: Idea) = Memory(idea.id, "", "", idea.created).whenText()

    /** a broken or locked database must not crash the app: null instead */
    private fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "idea store failed", e)
        null
    }

    companion object {
        private const val TAG = "IdeasActivity"
        private const val TITLE = "记下的灵感"

        /** from outside an activity (the card): a fresh list in its own task, apart from the settings */
        fun intent(context: Context): Intent = Intent(context, IdeasActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
