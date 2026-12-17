package com.timelock.im.uikit.preview

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.bumptech.glide.Glide
import com.timelock.im.uikit.R
import java.io.File

/**
 * 聊天图片全屏浏览器（支持左右滑动查看会话所有图片）。
 */
class TLIMImagePreviewActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.tlim_activity_image_preview)

        val urls = intent.getStringArrayListExtra(EXTRA_SOURCES).orEmpty()
        val startIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
        if (urls.isEmpty()) {
            finish()
            return
        }

        val viewPager = findViewById<ViewPager2>(R.id.tlim_vp_images)
        val tvIndicator = findViewById<TextView>(R.id.tlim_tv_indicator)

        viewPager.adapter = PreviewAdapter(urls) { finish() }
        viewPager.setCurrentItem(startIndex, false)
        tvIndicator.text = "${startIndex + 1} / ${urls.size}"

        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                tvIndicator.text = "${position + 1} / ${urls.size}"
            }
        })
    }

    private class PreviewAdapter(
        private val sources: List<String>,
        private val onTapClose: () -> Unit
    ) : RecyclerView.Adapter<PreviewAdapter.VH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val iv = ImageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            return VH(iv)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val src = sources[position]
            val loadTarget: Any = if (src.startsWith("http://", ignoreCase = true) || src.startsWith("https://", ignoreCase = true)) {
                src
            } else {
                File(src)
            }
            Glide.with(holder.imageView)
                .load(loadTarget)
                .into(holder.imageView)
            holder.imageView.setOnClickListener { onTapClose() }
        }

        override fun getItemCount(): Int = sources.size

        class VH(val imageView: ImageView) : RecyclerView.ViewHolder(imageView)
    }

    companion object {
        private const val EXTRA_SOURCES = "extra_sources"
        private const val EXTRA_INDEX = "extra_index"

        @JvmStatic
        fun actionStart(context: Context, sources: ArrayList<String>, index: Int) {
            val intent = Intent(context, TLIMImagePreviewActivity::class.java).apply {
                putStringArrayListExtra(EXTRA_SOURCES, sources)
                putExtra(EXTRA_INDEX, index)
            }
            context.startActivity(intent)
        }
    }
}
