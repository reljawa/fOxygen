package androidx.compose.runtime
import kotlin.reflect.KProperty
annotation class Stable
annotation class Immutable
class State<T>(var value:T)
fun <T> mutableStateOf(v:T)=State<T>(v)
operator fun <T> State<T>.getValue(a:Any?,prop:KProperty<*>)=value
operator fun <T> State<T>.setValue(a:Any?,prop:KProperty<*>, v:T){value=v}
class FloatState(var floatValue: Float)
fun mutableFloatStateOf(value: Float) = FloatState(value)
