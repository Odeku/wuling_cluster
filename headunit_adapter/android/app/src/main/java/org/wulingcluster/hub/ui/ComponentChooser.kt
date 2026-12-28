package org.wulingcluster.hub.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.wulingcluster.theme.ClusterComponent
import org.wulingcluster.theme.ComponentGroup
import org.wulingcluster.theme.WidgetType

private data class ComponentChoice(
    val label: String,
    val type: WidgetType?,
    val kind: ClusterComponent? = null,
) {
    val group = kind?.group?.label ?: "基础"
    private val aliases = when (kind) {
        ClusterComponent.ALERTS -> "故障弹窗 告警 ADAS"
        ClusterComponent.DRIVER_ASSIST -> "ADAS 车道"
        ClusterComponent.CAR -> "F510C F510S 自定义车模 车模换肤 车门 车灯 刹车 转向 远光 近光 雾灯"
        ClusterComponent.POWER_STATE -> "READY HV 经济+ 运动 模式"
        ClusterComponent.ENERGY -> "能源 SOC"
        ClusterComponent.CRUISE -> "定速 ACC"
        ClusterComponent.INDICATOR -> "READY HV 灯光"
        ClusterComponent.POWER_RAIL -> "能量回收"
        else -> ""
    }

    fun matches(query: String) = query.isBlank() ||
        "$group $label $aliases".contains(query.trim(), ignoreCase = true)
}

@Composable
internal fun ComponentChooser(
    key: String, close: () -> Unit, onChoose: (WidgetType?, ClusterComponent?) -> Unit,
) {
    val choices = remember(key) {
        buildList {
            typeLabels.forEach { (type, label) -> add(ComponentChoice(label, type)) }
            if (key == "new") add(ComponentChoice("车速组预设", null))
            ClusterComponent.entries.forEach {
                add(ComponentChoice(it.label, WidgetType.INSTRUMENT, it))
            }
        }
    }
    var group by remember(key) { mutableStateOf("全部") }
    var query by remember(key) { mutableStateOf("") }
    val visible = choices.filter { (group == "全部" || group == it.group) && it.matches(query) }
    StudioDialog(if (key == "component") "更换绘制组件" else "新建节点 · 组件库", close) {
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), placeholder = { Text("搜索组件，例如巡航、车模、导航") },
            trailingIcon = { if (query.isNotEmpty()) CompactChip("清空") { query = "" } },
        )
        Bar {
            for (label in listOf("全部", "基础") + ComponentGroup.entries.map { it.label }) {
                CompactChip(label, selected = group == label) { group = label }
            }
        }
        if (visible.isEmpty()) {
            Text("当前分类没有匹配的组件", color = BizColors.TextSecondary)
        } else {
            key(group, query) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(232.dp), modifier = Modifier.heightIn(max = 368.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(visible) { option ->
                        Action(option.label, modifier = Modifier.fillMaxWidth()) {
                            close()
                            onChoose(option.type, option.kind)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun VehicleExamples(s: StudioState) {
    Bar {
        for (model in listOf("F510S", "F510C")) {
            CompactChip(model, selected = s.vehicleModel == model) {
                s.vehicleModel = model
                if (model == "F510C") {
                    if (s.driving == "P") s.driving = "N"
                    s.lamps = s.lamps - "hdc"
                }
            }
        }
        for ((mode, label) in mapOf("N" to "标准", "E" to "经济", "e" to "经济+", "S" to "运动", "P" to "个性化")) {
            if (mode != "P" || s.vehicleModel == "F510S") {
                CompactChip(label, selected = s.driving == mode) { s.driving = mode }
            }
        }
    }
    Bar {
        listOf("自选", "巡航", "告警", "充电").forEachIndexed { i, label ->
            CompactChip(label, selected = s.scenario == i) { s.scenario = i }
        }
        CompactChip("HV 高压上电", selected = "hv" in s.lamps) {
            s.lamps = if ("hv" in s.lamps) s.lamps - "hv" else s.lamps + "hv"
        }
        CompactChip("关闭车门和车灯") { s.bodyWord = 0 }
    }
}
