package app.flexdroid.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import app.flexdroid.R

/** Shared screen: toolbar, optional header, search box, list, empty text and one button. */
abstract class BaseListActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(Themes.wrap(newBase))

    protected lateinit var header: TextView
    protected lateinit var search: EditText
    protected lateinit var progress: ProgressBar
    protected lateinit var list: RecyclerView
    protected lateinit var empty: TextView
    protected lateinit var action: MaterialButton

    /** The first screen has no back arrow. */
    protected open val showBack: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_list)
        setSupportActionBar(findViewById<MaterialToolbar>(R.id.toolbar))
        // Liquid Glass (optional): top bar / info card when present in layout.
        runCatching {
            val glass = findViewById<com.example.liquidglass.LiquidGlassView>(R.id.toolbar_glass)
            glass.backdropSource = findViewById(android.R.id.content)
            glass.enableDynamicBackground = true
        }
        runCatching {
            val infoGlass = findViewById<com.example.liquidglass.LiquidGlassView>(R.id.info_glass)
            infoGlass.backdropSource = findViewById(android.R.id.content)
            infoGlass.enableDynamicBackground = true
        }
        supportActionBar?.setDisplayHomeAsUpEnabled(showBack)

        header = findViewById(R.id.header)
        search = findViewById(R.id.search)
        progress = findViewById(R.id.progress)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        action = findViewById(R.id.action)
        list.layoutManager = LinearLayoutManager(this)
        // The rows sit in one rounded block, like a grouped table, with lines that start after the margin.
        list.clipToOutline = true
        val divider = DividerItemDecoration(this, DividerItemDecoration.VERTICAL)
        getDrawable(R.drawable.divider)?.let { divider.setDrawable(it) }
        list.addItemDecoration(divider)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    protected fun showHeader(text: CharSequence?) {
        header.text = text
        header.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** A small heading above the list, like the section titles of a grouped table. */
    protected fun showSection(text: CharSequence?) {
        val section = findViewById<TextView>(R.id.section)
        section.text = text?.toString()?.uppercase()
        section.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    protected fun showEmpty(text: CharSequence?) {
        empty.text = text
        empty.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    protected fun hideAction() {
        action.visibility = View.GONE
    }

    protected fun showAction(textRes: Int, onClick: () -> Unit) {
        action.setText(textRes)
        action.visibility = View.VISIBLE
        action.setOnClickListener { onClick() }
    }

    protected fun enableSearch(onChange: (String) -> Unit) {
        search.visibility = View.VISIBLE
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
        })
    }
}
