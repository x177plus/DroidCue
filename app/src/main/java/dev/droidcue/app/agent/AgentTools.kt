package dev.droidcue.app.agent

import dev.droidcue.app.provider.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

object AgentTools {
    /**
     * Removes the device-injected `snapshotId` requirement from a tool spec. Used by the vision
     * locator whose calls never carry a snapshot id (the app injects the current one).
     */
    fun withoutSnapshotId(spec: ToolSpec): ToolSpec {
        val properties = spec.parameters["properties"]?.let { it as kotlinx.serialization.json.JsonObject } ?: return spec
        val strippedProperties = buildJsonObject {
            properties.forEach { (key, value) -> if (key != "snapshotId") put(key, value) }
        }
        val required = (spec.parameters["required"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            ?.filter { it != "snapshotId" }
            .orEmpty()
        val parameters = buildJsonObject {
            spec.parameters.forEach { (key, value) ->
                when (key) {
                    "properties" -> put("properties", strippedProperties)
                    "required" -> if (required.isNotEmpty()) {
                        putJsonArray("required") { required.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
                    }
                    else -> put(key, value)
                }
            }
        }
        return spec.copy(parameters = parameters)
    }

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun intProp(description: String) = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    private fun numberProp(description: String) = buildJsonObject {
        put("type", "number")
        put("description", description)
    }

    private fun booleanProp(description: String) = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    private fun schema(required: List<String>, properties: Map<String, JsonObject>) = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            properties.forEach { (name, schema) -> put(name, schema) }
        }
        putJsonArray("required") {
            required.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
        }
        put("additionalProperties", false)
    }

    val specs: List<ToolSpec> = listOf(
        ToolSpec(
            name = "tap",
            description = "点击界面元素或截图坐标。优先传 elementId（来自当前 snapshot）；只有树中找不到时才用 x/y（0-1000 归一化坐标）。",
            parameters = schema(
                required = listOf("snapshotId"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "elementId" to intProp("当前快照中的元素编号"),
                    "x" to numberProp("归一化 x 坐标 0-1000"),
                    "y" to numberProp("归一化 y 坐标 0-1000"),
                ),
            ),
        ),
        ToolSpec(
            name = "set_toggle",
            description = "设置或切换开关控件（checkable）：value=true 打开、false 关闭，省略则切换。已是目标状态时不点击；点击后会回读 checked 校验，失败会尝试安全回退。",
            parameters = schema(
                required = listOf("snapshotId", "elementId"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "elementId" to intProp("当前快照中的开关元素编号"),
                    "value" to booleanProp("目标状态：true 打开，false 关闭；省略表示切换到相反状态"),
                ),
            ),
        ),
        ToolSpec(
            name = "long_press",
            description = "长按指定元素。",
            parameters = schema(
                required = listOf("snapshotId", "elementId"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "elementId" to intProp("当前快照中的元素编号"),
                ),
            ),
        ),
        ToolSpec(
            name = "type",
            description = "向可编辑输入框输入文本（ACTION_SET_TEXT，失败时剪贴板粘贴）。text 不能为空或空白；清空输入框请使用 clear_text。",
            parameters = schema(
                required = listOf("snapshotId", "elementId", "text"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "elementId" to intProp("当前快照中的元素编号"),
                    "text" to stringProp("要输入的完整文本"),
                ),
            ),
        ),
        ToolSpec(
            name = "clear_text",
            description = "清空指定输入框。",
            parameters = schema(
                required = listOf("snapshotId", "elementId"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "elementId" to intProp("当前快照中的元素编号"),
                ),
            ),
        ),
        ToolSpec(
            name = "scroll",
            description = "滚动页面或指定可滚动元素。",
            parameters = schema(
                required = listOf("snapshotId", "direction"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "direction" to buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            listOf("down", "up").forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                        })
                    },
                    "elementId" to intProp("可选：可滚动元素编号"),
                ),
            ),
        ),
        ToolSpec(
            name = "swipe",
            description = "按归一化坐标滑动（0-1000）。",
            parameters = schema(
                required = listOf("snapshotId", "x1", "y1", "x2", "y2"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "x1" to numberProp("起点 x 0-1000"),
                    "y1" to numberProp("起点 y 0-1000"),
                    "x2" to numberProp("终点 x 0-1000"),
                    "y2" to numberProp("终点 y 0-1000"),
                    "durationMs" to intProp("可选，默认 300ms"),
                ),
            ),
        ),
        ToolSpec(
            name = "press_key",
            description = "系统按键：back / home / recents / notifications。",
            parameters = schema(
                required = listOf("snapshotId", "key"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "key" to buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            listOf("back", "home", "recents", "notifications").forEach {
                                add(kotlinx.serialization.json.JsonPrimitive(it))
                            }
                        })
                    },
                ),
            ),
        ),
        ToolSpec(
            name = "launch_app",
            description = "按应用显示名或包名打开 App（不依赖桌面图标）。package 与 app 至少提供一个（同时提供时用 package）；app 忽略大小写精确匹配本机桌面应用名，找不到或匹配到多个不同包名时会明确失败不启动。",
            parameters = schema(
                required = emptyList(),
                properties = mapOf(
                    "package" to stringProp("Android 包名，如 com.android.settings"),
                    "app" to stringProp("应用显示名（忽略大小写精确匹配），如 淘宝、设置"),
                ),
            ),
        ),
        ToolSpec(
            name = "open_url",
            description = "打开一个 Deep Link/URL。",
            parameters = schema(
                required = listOf("url"),
                properties = mapOf("url" to stringProp("要打开的 URL")),
            ),
        ),
        ToolSpec(
            name = "wait_for",
            description = "等待界面出现指定文本，最多 timeoutMs（默认 3000ms）。",
            parameters = schema(
                required = listOf("snapshotId", "text"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "text" to stringProp("等待出现的文本"),
                    "timeoutMs" to intProp("超时毫秒，默认 3000"),
                ),
            ),
        ),
        ToolSpec(
            name = "wait",
            description = "固定时长等待（不依赖界面文本）：用于停留、等待倒计时或浏览计时，100-10000 毫秒，最多 10 秒，可重复调用；等待期间可被取消并受任务剩余预算约束。",
            parameters = schema(
                required = listOf("ms"),
                properties = mapOf(
                    "ms" to intProp("等待毫秒数（100-10000）"),
                ),
            ),
        ),
        ToolSpec(
            name = OverlayControlPolicy.TOOL_NAME,
            description = "控制 DroidCue 自己的悬浮窗（不是当前目标应用里的控件）：action=collapse 表示上滑收起并贴到屏幕顶部边缘，action=expand 表示展开悬浮窗。无需 snapshotId，在任意界面（包括 DroidCue 自身界面）都可直接调用；不要用 swipe/tap 去拖动或点击悬浮窗。",
            parameters = schema(
                required = listOf("action"),
                properties = mapOf(
                    "action" to buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            OverlayControlPolicy.ACTIONS.forEach {
                                add(kotlinx.serialization.json.JsonPrimitive(it))
                            }
                        })
                        put("description", "悬浮窗操作：collapse 上滑收起贴边 / expand 展开")
                    },
                ),
            ),
        ),
        ToolSpec(
            name = "repeat",
            description = "宿主计次循环：一次规划后由宿主重复执行同一个明确动作并计次（1-20）。" +
                "action=tap/set_toggle 必须用 text/resourceId/description 至少一个精确匹配同一元素（按视觉顺序取最上面的未处理项；set_toggle 仅匹配可切换开关，value 省略为切换）；" +
                "action=scroll 仅用 direction=up/down 滚动页面。每轮重新观察、重新定位并逐次走确认/安全检查与回读；" +
                "达到次数、目标消失、应用/窗口变化、滚动无变化或动作预算用尽时停止并返回实际进度与原因。",
            parameters = schema(
                required = listOf("snapshotId", "action", "count"),
                properties = mapOf(
                    "snapshotId" to stringProp("当前快照 ID"),
                    "action" to buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            listOf("tap", "set_toggle", "scroll").forEach {
                                add(kotlinx.serialization.json.JsonPrimitive(it))
                            }
                        })
                        put("description", "要重复的动作：tap / set_toggle / scroll")
                    },
                    "count" to intProp("重复次数 1-20"),
                    "text" to stringProp("可选：目标元素文本（trim 后精确匹配；tap/set_toggle 需 text/resourceId/description 至少一个）"),
                    "resourceId" to stringProp("可选：目标元素 resourceId（精确或后缀匹配）"),
                    "description" to stringProp("可选：目标元素 contentDescription（trim 后精确匹配）"),
                    "value" to booleanProp("仅 set_toggle 可用：true 打开、false 关闭，省略为切换"),
                    "direction" to buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            listOf("up", "down").forEach {
                                add(kotlinx.serialization.json.JsonPrimitive(it))
                            }
                        })
                        put("description", "仅 scroll 必需：滚动方向 up/down")
                    },
                ),
            ),
        ),
        ToolSpec(
            name = RouteBudgetPolicy.PLAN_TOOL,
            description = "记录 1-5 条按可能性排序的探索路线并按探索树记录每个界面的尝试（候选路线 1-5 条，无固定路线尝试次数或连续无进展次数上限；同一界面重复相同无效动作会被 exploration_edge_repeat 拒绝，界面无效尝试过多会被 exploration_node_exhausted 关闭，此时改用其他操作或调用 next_route(reason) 回溯切换路线；全部候选失败才以 route_budget_exhausted 结束；全局最多 30 个动作）。打开目标 App 看到首屏后调用；任务中可更新候选列表，但不会重置尝试次数、当前路线、探索树或已见界面。",
            parameters = schema(
                required = listOf("routes"),
                properties = mapOf(
                    "routes" to buildJsonObject {
                        put("type", "array")
                        put("description", "候选路线文本，1-5 条，每条 trim 后非空、不重复且不超过 60 字，按可能性从高到低排序")
                        putJsonObject("items") { put("type", "string") }
                        put("minItems", RouteBudgetPolicy.MIN_ROUTES)
                        put("maxItems", RouteBudgetPolicy.MAX_ROUTES)
                    },
                ),
            ),
        ),
        ToolSpec(
            name = RouteBudgetPolicy.NEXT_TOOL,
            description = "当前路线明显走不通或收到 exploration_edge_repeat / exploration_node_exhausted 时调用：记录失败原因、放弃当前路线并切到下一条未尝试的候选路线（探索树保留已访问界面与已尝试动作，不重置）。返回值会提示回溯到上一级/分叉界面需要按返回键的步数；所有候选路线都失败时以 route_budget_exhausted 结束并汇报已试/未试路线和探索树。",
            parameters = schema(
                required = listOf("reason"),
                properties = mapOf("reason" to stringProp("当前路线走不通的原因（简短文本）")),
            ),
        ),
        ToolSpec(
            name = "finish",
            description = "任务完成或需要回答问题时调用。summary 给用户的结果；evidence 填当前屏幕上能证明成功的准确文本片段（回答类任务/无法回读时可为空）。",
            parameters = schema(
                required = listOf("summary"),
                properties = mapOf(
                    "summary" to stringProp("面向用户的最终结果"),
                    "evidence" to stringProp("当前屏幕回读到的证据文本，可为空"),
                ),
            ),
        ),
    )
}
