# Keep reflection targets used for optional Jetpack Compose fail-closed masking.
-dontwarn androidx.compose.ui.**
-dontwarn androidx.fragment.app.**
-keepnames class androidx.compose.ui.platform.AndroidComposeView
-keepclassmembers class androidx.compose.ui.platform.AndroidComposeView {
    *** getRoot(...);
}
-keepclassmembers class androidx.compose.ui.node.LayoutNode {
    *** getChildren*(...);
    *** getZSortedChildren(...);
    *** getOuterCoordinator*(...);
    *** getCoordinates(...);
    *** getCollapsedSemantics*(...);
    *** getSemanticsConfiguration(...);
    *** getModifierInfo(...);
    *** isTransparent(...);
}
-keepclassmembers class androidx.compose.ui.layout.ModifierInfo {
    *** getModifier(...);
}
-keepclassmembers class androidx.compose.runtime.collection.MutableVector {
    *** asMutableList(...);
}
-keepclasseswithmembernames class * {
    androidx.compose.ui.graphics.painter.Painter painter;
}
-keepnames class **PainterElement
-keepnames class **TextStringSimpleElement
-keepnames class **TextAnnotatedStringElement
-keepnames class **SelectableTextAnnotatedStringElement
-keepclassmembers class **TextStringSimpleElement {
    int overflow;
    androidx.compose.ui.text.TextStyle style;
}
-keepclassmembers class **TextAnnotatedStringElement {
    int overflow;
    androidx.compose.ui.text.TextStyle style;
    androidx.compose.ui.text.AnnotatedString text;
}
-keepclassmembers class **SelectableTextAnnotatedStringElement {
    int overflow;
    androidx.compose.ui.text.TextStyle style;
    androidx.compose.ui.text.AnnotatedString text;
}
# Keep CompoundButton label getters (e.g. SwitchCompat) inspected via reflection for text masking.
-keepclassmembers class * extends android.widget.CompoundButton {
    public java.lang.CharSequence getTextOn();
    public java.lang.CharSequence getTextOff();
}
