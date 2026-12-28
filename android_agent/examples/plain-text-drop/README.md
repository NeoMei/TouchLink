# 让自有应用的 EditText 支持无障碍拖放

[PlainTextDrop.java](PlainTextDrop.java) 是供接收方应用选择接入的单文件示例。适合 Android 12L 及以上、允许接收单项纯文本的普通备注框。只在自己的应用内调用。TouchLink 无法跨进程替第三方界面设置监听器。

标准 EditText 通常已支持 ACTION_SET_TEXT 或输入法写入，这两种方式可用时不需要拖放。自定义控件若禁用了这些入口、同时希望保留原生文本拖放，可以使用此示例。

## 接入

将 Java 文件放入接收方应用的源码目录，按需调整包名。示例使用 compileSdk 35，在主线程创建界面时为指定输入框调用一次。以下示例假设表单提供了实时的编辑许可。

```java
boolean installed = PlainTextDrop.install(noteField, () ->
        form.isEditingAllowed() && !form.isSubmitting());
```

安装失败时不要覆盖已有监听器，也不要通过第二种方法强制写入。Android 16 的 [View.canAcceptAccessibilityDrop](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-16.0.0_r1/core/java/android/view/View.java#16270) 在控件接受拖动开始事件之后，还会检查它是否注册了拖放或接收内容监听器。注册可使系统为合适的目标提供 ACTION_DRAG_DROP。不要在运行时伪造节点动作。

## 行为和限制

- 示例仅适用于尚未配置内容接收器的普通文本框。密码框、其他输入类型和可识别的敏感输入框不启用。不要给敏感内容、自动提交表单或已有自定义接收策略的控件接入。
- 系统处理实际插入和 InputFilter。示例不调用 setText，不使用剪贴板，也不发起提交。非拖放内容原样交回控件。
- 对该输入框的**所有拖放**都生效，包括用户手动拖入。仅允许窗口有焦点、可见、可编辑且为空的目标接收一项非空纯文本。富文本、URI、Intent、非纯文本 MIME 和多个项目均被拒绝。内容落下时复查应用回调，返回 false 将阻止插入。
- 回调代表接收方自身的业务许可。剪辑标签、文本和敏感标记不能证明来源。仅应在接受任意外部纯文本的字段使用，应用仍要执行自己的输入校验。接收事件的返回值不能单独证明写入成功。
- [一加 Android 16 实测与原始记录](../../../验收/2026-12-27-oneplus-edittext/验收结果.md) 列出真机覆盖范围和限制。
