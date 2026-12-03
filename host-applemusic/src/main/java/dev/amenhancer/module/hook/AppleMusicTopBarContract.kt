package dev.amenhancer.module.hook

import android.content.Context
import android.graphics.Rect
import android.view.View
import org.json.JSONObject
import java.lang.reflect.Proxy
import kotlin.math.roundToInt

internal class AppleMusicTopBarContract(loader: ClassLoader, names: JSONObject) {
    private val members = FragmentProfileMembers(
        loader, names.getJSONObject("members"), "topBarActions.members",
        FragmentMemberRequirements(
            methods = setOf("button", "clickableModifier", "materialize", "local", "slotKey", "positioned", "graphicsLayer", "setAlpha", "mutableState",
                "getState", "setState", "invokeClick", "isAttached", "size", "localToWindow", "childManager", "fragmentView"),
            fields = setOf("localView", "unit", "sortCallbackVariant", "buttonContent", "buttonLabel", "primaryFragment"),
        ),
    )
    private val labels = names.getJSONObject("labels")
    private val sortLabel = names.getString("sortLabel")
    private val sortVariant = names.getInt("sortCallbackVariant")
    private val sortCallbackVariant = members.field("sortCallbackVariant")
    private val buttonContent = members.field("buttonContent")
    private val buttonLabel = members.field("buttonLabel")
    private val slotKey = members.method("slotKey")
    private val local = members.method("local")
    private val positioned = members.method("positioned")
    private val graphicsLayer = members.method("graphicsLayer")
    private val alpha = members.method("setAlpha")
    private val mutableState = members.method("mutableState")
    private val getState = members.method("getState")
    private val setState = members.method("setState")
    private val invokeClick = members.method("invokeClick")
    private val isAttached = members.method("isAttached")
    private val size = members.method("size")
    private val localToWindow = members.method("localToWindow")
    private val childManager = members.method("childManager")
    private val fragmentView = members.method("fragmentView")
    private val primaryFragment = members.field("primaryFragment")
    private val localView = members.field("localView").get(null)
    private val unit = members.field("unit").get(null)
    private val callbackClass = positioned.parameterTypes[1]
    private val callbackLoader = callbackClass.classLoader
    val button = members.method("button")
    val clickableModifier = members.method("clickableModifier")
    val materialize = members.method("materialize")
    val pageContainer = names.getString("pageContainer")

    fun pageManager(owner: Any): Any = checkNotNull(childManager.invoke(owner))

    fun primaryPage(manager: Any): View? = primaryFragment.get(manager)?.let { fragmentView.invoke(it) as? View }

    fun label(slot: Any): String? {
        val content = buttonContent.get(slot) ?: return null
        if (content.javaClass != buttonLabel.declaringClass) return null
        return buttonLabel.get(content) as? String
    }

    fun slotKey(composer: Any): Long = slotKey.invoke(composer) as Long

    fun ownerView(composer: Any): View? = local.invoke(composer, localView) as? View

    fun labels(context: Context): Map<String, TopBarActionIcon> = buildMap {
        for (role in labels.keys()) {
            val names = labels.getJSONArray(role)
            val icon = TopBarActionIcon.valueOf(role)
            for (index in 0 until names.length()) {
                val name = names.getString(index)
                val id = context.resources.getIdentifier(name, "string", context.packageName)
                check(id != 0) { "Missing toolbar string $name" }
                put(context.getString(id), icon)
            }
        }
    }

    fun icon(labels: Map<String, TopBarActionIcon>, label: String, callback: Any): TopBarActionIcon? {
        val icon = labels[label] ?: return null
        if (icon != TopBarActionIcon.More || !sortCallbackVariant.declaringClass.isInstance(callback) ||
            sortCallbackVariant.getInt(callback) != sortVariant
        ) return icon
        return TopBarActionIcon.Sort
    }

    fun actionLabel(context: Context, icon: TopBarActionIcon, label: String): String {
        if (icon != TopBarActionIcon.Sort) return label
        val id = context.resources.getIdentifier(sortLabel, "string", context.packageName)
        return if (id != 0) context.getString(id) else label
    }

    fun newVisibilityState(hidden: Boolean): Any = checkNotNull(mutableState.invoke(null, hidden))

    fun setNativeHidden(state: Any, hidden: Boolean) {
        setState.invoke(state, hidden)
    }

    fun isNativeHidden(state: Any): Boolean = getState.invoke(state) == true

    fun wrap(modifier: Any, state: Any, onPosition: (Any) -> Unit): Any {
        val geometry = callback(onPosition)
        val graphics = callback { scope -> alpha.invoke(scope, if (isNativeHidden(state)) 0f else 1f) }
        val tracked = positioned.invoke(null, modifier, geometry)
        return checkNotNull(graphicsLayer.invoke(null, tracked, graphics))
    }

    fun isAttached(coordinates: Any): Boolean = isAttached.invoke(coordinates) == true

    fun bounds(coordinates: Any, result: Rect): Boolean {
        if (!isAttached(coordinates)) return false
        val dimensions = size.invoke(coordinates) as Long
        val width = (dimensions shr 32).toInt()
        val height = dimensions.toInt()
        if (width <= 0 || height <= 0) return false
        val topLeft = localToWindow.invoke(coordinates, 0L) as Long
        val x = Float.fromBits((topLeft shr 32).toInt())
        val y = Float.fromBits(topLeft.toInt())
        if (!x.isFinite() || !y.isFinite()) return false
        val left = x.roundToInt()
        val top = y.roundToInt()
        result.set(left, top, left + width, top + height)
        return true
    }

    fun click(callback: Any) {
        invokeClick.invoke(callback)
    }

    private fun callback(block: (Any) -> Unit): Any = Proxy.newProxyInstance(callbackLoader, arrayOf(callbackClass)) { proxy, method, args ->
        when (method.name) {
            "invoke" -> {
                runCatching { args?.firstOrNull()?.let(block) }
                    .onFailure { reportToolbarFailure("update toolbar modifier", it) }
                unit
            }
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "AM++ toolbar modifier"
            else -> null
        }
    }
}
