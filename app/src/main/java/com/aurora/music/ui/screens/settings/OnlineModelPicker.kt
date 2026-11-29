package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.music.ui.ios5.Ios5Cell
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Rows

/**
 * 在线模型的「文件夹式」选择器：按 `vendor/model` 的前缀分组，
 * 点击分组展开 / 收起，避免 OpenRouter 这类端点一次铺开几百个模型。
 *
 * 所有选择在线模型的地方（在线配置、歌曲介绍旧入口）共用这一份 UI。
 */
sealed interface OnlineModelRow {
    val key: String

    data class Group(val name: String, val models: List<String>) : OnlineModelRow {
        override val key: String = "g:$name"
    }

    data class Leaf(val model: String, val indented: Boolean) : OnlineModelRow {
        override val key: String = "m:$model"
    }
}

fun buildOnlineModelRows(models: List<String>, expandedGroups: Set<String>): List<OnlineModelRow> {
    val grouped = models.filter { it.contains('/') }
        .groupBy { it.substringBefore('/') }
        .toSortedMap()
    val flat = models.filterNot { it.contains('/') }

    return buildList {
        flat.forEach { add(OnlineModelRow.Leaf(model = it, indented = false)) }
        grouped.forEach { (name, members) ->
            add(OnlineModelRow.Group(name = name, models = members))
            if (name in expandedGroups) {
                members.forEach { add(OnlineModelRow.Leaf(model = it, indented = true)) }
            }
        }
    }
}

/** 当前模型所在的分组；没有 `/` 的模型返回 null。 */
fun onlineModelGroupOf(model: String): String? =
    model.takeIf { it.contains('/') }?.substringBefore('/')

fun LazyListScope.onlineModelPickerSection(
    models: List<String>,
    selected: String,
    expandedGroups: Set<String>,
    onToggleGroup: (String) -> Unit,
    onSelect: (String) -> Unit,
) {
    item { Ios5SectionTitle("可用模型（${models.size}）") }
    ios5Rows(
        data = buildOnlineModelRows(models, expandedGroups),
        key = { it.key },
    ) { _, row ->
        when (row) {
            is OnlineModelRow.Group -> {
                val open = row.name in expandedGroups
                val selectedInGroup = selected in row.models
                Ios5Cell(
                    title = row.name,
                    count = row.models.size.toString(),
                    showChevron = false,
                    onClick = { onToggleGroup(row.name) },
                    leading = {
                        Text(
                            if (open) "▼" else "▶",
                            color = Ios5Colors.TextSecondary,
                            fontSize = 10.sp,
                        )
                    },
                    trailing = {
                        if (selectedInGroup) {
                            Text(
                                "✓",
                                color = Ios5Colors.IosBlue,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    },
                )
            }

            is OnlineModelRow.Leaf -> {
                val checked = row.model == selected
                Ios5Cell(
                    title = row.model,
                    showChevron = false,
                    onClick = { onSelect(row.model) },
                    leading = if (row.indented) {
                        { Spacer(Modifier.width(22.dp)) }
                    } else {
                        null
                    },
                    trailing = {
                        if (checked) {
                            Text(
                                "✓",
                                color = Ios5Colors.IosBlue,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    },
                )
            }
        }
    }
    ios5FootNote("点击带 ▶ 的分组展开，再点一次收起。")
}
