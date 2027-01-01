package com.rabbitc.hanbao.ui.local

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.local.LocalModelCatalog
import com.rabbitc.hanbao.core.local.LocalModelFit
import com.rabbitc.hanbao.core.local.LocalModelSpec
import com.rabbitc.hanbao.core.local.LocalModelState
import com.rabbitc.hanbao.databinding.ItemLocalModelBinding

/**
 * 本机大模型档位列表：每个档位一张卡片，按下载状态与是否启用切换按钮。
 *
 * 列表数据是固定的全档位清单（[LocalModelCatalog.SPECS]），状态与就绪集合由页面
 * 通过属性灌进来；属性变化时整表刷新（档位只有 8 个，整刷开销可忽略）。
 */
class LocalModelAdapter(
    private val onAction: (LocalModelSpec) -> Unit,
    private val onUse: (LocalModelSpec) -> Unit,
    private val onDelete: (LocalModelSpec) -> Unit,
) : ListAdapter<LocalModelSpec, LocalModelAdapter.VH>(DIFF) {

    // ---- 页面灌入的状态 ----
    /** 当前下载状态（全局同一时刻只下一个档位）。 */
    var state: LocalModelState = LocalModelState.Idle
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount)
        }

    /** 已下载就绪的档位 id 集合。 */
    var readyIds: Set<String> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount)
        }

    /** 当前启用的档位 id；null 表示没有启用的本机模型。 */
    var activeId: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount)
        }

    /** 构建期嵌入的档位 id；内置项隐藏下载与删除按钮，也不能覆盖。 */
    var lockedIds: Set<String> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount)
        }

    /** 整机内存（MB），用来给每个档位打适配标签。 */
    var ramMb: Int = 0
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount)
        }

    // ---- 列表项 ----
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLocalModelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    inner class VH(private val b: ItemLocalModelBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(spec: LocalModelSpec) {
            val ctx = b.root.context
            val ready = spec.id in readyIds
            val active = spec.id == activeId
            val locked = spec.id in lockedIds
            val downloading = (state as? LocalModelState.Downloading)?.takeIf { it.modelId == spec.id }
            val failed = (state as? LocalModelState.Failed)?.takeIf { it.modelId == spec.id }

            // ---- 标题与适配标签 ----
            b.title.text = spec.title
            val fit = LocalModelCatalog.fitFor(spec, ramMb)
            b.fitTag.isVisible = fit != LocalModelFit.UNKNOWN
            b.fitTag.text = when (fit) {
                LocalModelFit.RECOMMENDED -> ctx.getString(R.string.local_llm_fit_recommended)
                LocalModelFit.RUNNABLE -> ctx.getString(R.string.local_llm_fit_runnable)
                LocalModelFit.HEAVY -> ctx.getString(R.string.local_llm_fit_heavy)
                LocalModelFit.UNSUPPORTED -> ctx.getString(R.string.local_llm_fit_unsupported)
                LocalModelFit.UNKNOWN -> ""
            }
            b.detail.text = LocalModelCatalog.summary(spec)

            // ---- 状态行与进度 ----
            if (downloading != null) {
                b.status.text = ctx.getString(
                    R.string.local_llm_status_downloading,
                    downloading.percent,
                    LocalModelCatalog.formatBytes(downloading.downloadedBytes),
                    LocalModelCatalog.formatBytes(downloading.totalBytes),
                )
                b.status.isVisible = true
                b.progress.isVisible = true
                b.progress.progress = downloading.percent
            } else if (failed != null) {
                b.status.text = failed.message
                b.status.isVisible = true
                b.progress.isVisible = false
            } else if (ready) {
                b.status.text = if (locked) {
                    ctx.getString(R.string.local_llm_status_builtin)
                } else {
                    ctx.getString(
                        if (active) R.string.local_llm_status_in_use else R.string.local_llm_status_ready,
                    )
                }
                b.status.isVisible = true
                b.progress.isVisible = false
            } else {
                b.status.text = ""
                b.status.isVisible = false
                b.progress.isVisible = false
            }

            // ---- 操作按钮 ----
            b.btnAction.isVisible = !ready && !locked
            if (downloading != null) {
                b.btnAction.text = ctx.getString(R.string.local_action_cancel)
            } else if (failed != null) {
                b.btnAction.text = ctx.getString(R.string.local_action_retry)
            } else {
                b.btnAction.text = ctx.getString(R.string.local_action_download)
            }
            b.btnAction.setOnClickListener { onAction(spec) }

            b.btnUse.isVisible = ready
            b.btnUse.text = if (active) {
                ctx.getString(R.string.local_llm_action_in_use)
            } else {
                ctx.getString(R.string.local_llm_action_use)
            }
            b.btnUse.isEnabled = !active
            b.btnUse.setOnClickListener { onUse(spec) }

            b.btnDelete.isVisible = ready && !locked
            b.btnDelete.text = ctx.getString(R.string.local_action_delete)
            b.btnDelete.setOnClickListener { onDelete(spec) }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<LocalModelSpec>() {
            override fun areItemsTheSame(oldItem: LocalModelSpec, newItem: LocalModelSpec) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: LocalModelSpec, newItem: LocalModelSpec) =
                oldItem == newItem
        }
    }
}
