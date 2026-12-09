package io.github.capsopasme.assistant.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.capsopasme.assistant.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings → 对话历史: the stored conversations with the model. Search titles and messages, tap one
 * to read and copy it, delete one or all. (The panel lists them too, for continuing one.)
 */
class ChatHistoryActivity : AppCompatActivity() {

    private val store by lazy { ChatHistoryStore.get(applicationContext) }
    private val adapter = Adapter()
    private lateinit var empty: TextView
    private var query = ""
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = "对话历史"
            setNavigationIcon(R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
            menu.add("全部清空").setOnMenuItemClickListener { confirmClear(); true }
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot)) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val search = EditText(this).apply {
            hint = "搜索标题和内容"
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            maxLines = 1
            setBackgroundResource(R.drawable.input_background)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            setHintTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    load(debounce = true)
                }
            })
        }
        box.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), dp(4), dp(16), dp(8))
        })
        val frame = FrameLayout(this)
        val list = ListView(this).apply {
            adapter = this@ChatHistoryActivity.adapter
            divider = null
            setOnItemClickListener { _, _, pos, _ -> show(this@ChatHistoryActivity.adapter.items[pos]) }
            setOnItemLongClickListener { _, _, pos, _ -> confirmDelete(this@ChatHistoryActivity.adapter.items[pos]); true }
        }
        empty = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            visibility = View.GONE
        }
        frame.addView(list)
        frame.addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        box.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        findViewById<FrameLayout>(R.id.settingsContainer).addView(box)
    }

    override fun onResume() {
        super.onResume()
        load(debounce = false)
    }

    private fun load(debounce: Boolean) {
        loadJob?.cancel()
        val q = query
        loadJob = lifecycleScope.launch {
            if (debounce) delay(250)
            val items = withContext(Dispatchers.IO) { runCatching { store.sessions(LIMIT, 0, q) }.getOrDefault(emptyList()) }
            adapter.items = items
            adapter.notifyDataSetChanged()
            empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            empty.text = if (q.isBlank()) "还没有对话记录。\n在面板里问过大模型的对话会保存在这里。" else "没有找到「$q」"
        }
    }

    /** the whole conversation, to read and copy */
    private fun show(s: ChatSession) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { store.transcript(s.id) }.getOrDefault("") }
            val head = "${s.whenText()} · ${s.provider} ${s.model}\n\n"
            // a very long one is shown from its end; copying gives all of it
            val shown = if (text.length > SHOW_MAX) "…\n" + text.takeLast(SHOW_MAX) else text
            MaterialAlertDialogBuilder(this@ChatHistoryActivity)
                .setTitle(s.title)
                .setMessage(head + shown)
                .setPositiveButton("复制全部") { _, _ ->
                    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("对话", text))
                    Toast.makeText(this@ChatHistoryActivity, "已复制", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("删除") { _, _ -> confirmDelete(s) }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun confirmDelete(s: ChatSession) {
        MaterialAlertDialogBuilder(this).setMessage("删除「${s.title}」这段对话？")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { runCatching { store.delete(s.id) } }
                    load(debounce = false)
                }
            }
            .setNegativeButton("取消", null).show()
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this).setMessage("清空全部对话历史？无法恢复。")
            .setPositiveButton("清空") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { runCatching { store.clear() } }
                    load(debounce = false)
                }
            }
            .setNegativeButton("取消", null).show()
    }

    private inner class Adapter : BaseAdapter() {
        var items: List<ChatSession> = emptyList()

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(12))
                addView(TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                })
            }
            val s = items[position]
            (row.getChildAt(0) as TextView).text = s.title
            (row.getChildAt(1) as TextView).text = "${s.whenText()} · ${s.rounds} 轮 · ${s.provider}"
            return row
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        /** search results / the list: the setting keeps at most 300 */
        private const val LIMIT = 1000
        private const val SHOW_MAX = 20_000
    }
}
