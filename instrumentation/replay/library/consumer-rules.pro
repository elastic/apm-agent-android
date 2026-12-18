# Keep reflection targets used for optional Jetpack Compose fail-closed masking.
-dontwarn androidx.compose.ui.**
-dontwarn androidx.fragment.app.**
-keepnames class androidx.compose.ui.platform.AndroidComposeView
-keepclassmembers class androidx.compose.ui.node.LayoutNode {
    *** getChildren*(...);
    *** getOuterCoordinator*(...);
    *** getCollapsedSemantics*(...);
}
-keepclasseswithmembernames class * {
    androidx.compose.ui.graphics.painter.Painter painter;
}
-keepnames class **PainterElement
