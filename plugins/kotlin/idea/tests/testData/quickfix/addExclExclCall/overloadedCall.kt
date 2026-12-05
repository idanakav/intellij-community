// "Add non-null asserted (foo!!) call" "true"
// K2_ERROR: NONE_APPLICABLE
// K2_ERROR: UNSAFE_CALL
// K2_AFTER_ERROR: NONE_APPLICABLE

class Foo {
    fun bar(s: String) {}
    fun bar(i: Int) {}
}

fun test(foo: Foo?) {
    foo.<caret>bar(1.0)
}
// FUS_QUICKFIX_NAME: org.jetbrains.kotlin.idea.quickfix.AddExclExclCallFix
