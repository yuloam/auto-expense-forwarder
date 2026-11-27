# AndroidX Test uses these compile-time checking annotations. They have no runtime behavior.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.MustBeClosed

# adb am instrument selects these tests by exact class and method name.
-keep class io.openbot.autoexpense.ExpenseUiTest { *; }
