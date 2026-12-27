package com.apm.memory.leak

import android.app.Application
import android.content.Context
import android.view.View
import androidx.lifecycle.ViewModel

/**
 * ViewModel 泄漏检测器。
 * 通过反射检查 ViewModel 的字段是否持有非 Application 的 Context 或 View 引用。
 * 这些引用会导致 Activity/Fragment 无法被回收。
 */
internal class ViewModelLeakDetector {

    /**
     * 检查单个 ViewModel 是否存在泄漏风险。
     * 遍历 ViewModel 的所有声明字段，检查是否持有非 Application 的 Context 或 View。
     *
     * @param viewModel 要检查的 ViewModel
     * @return 泄漏检测结果，无风险返回 null
     */
    fun checkViewModel(viewModel: ViewModel): LeakResult? {
        val suspectFields = mutableListOf<String>()
        // 沿继承链遍历至 ViewModel 基类，覆盖 BaseViewModel 中持有的泄漏字段，同时隔离受限字段的反射异常。
        var type: Class<*>? = viewModel.javaClass
        while (type != null && type != ViewModel::class.java && type != Any::class.java) {
            type.declaredFields.forEach { field ->
                val value = runCatching {
                    field.isAccessible = true
                    field.get(viewModel)
                }.getOrNull() ?: return@forEach
                // Application 与进程同生命周期（如 AndroidViewModel），仅标记非 Application 的 Context 或 View 引用
                if ((value is Context && value !is Application) || value is View) {
                    suspectFields += "${field.name}: ${value.javaClass.name}"
                }
            }
            type = type.superclass
        }
        return if (suspectFields.isNotEmpty()) {
            LeakResult(leakClass = viewModel.javaClass.name, type = LeakType.VIEW_MODEL, suspectFields = suspectFields)
        } else null
    }
}
