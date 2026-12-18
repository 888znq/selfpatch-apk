package com.selfpatch.app.kt

object KtPing2 {
    fun ping(): String = "kotlin ok " + listOf(1, 2, 3).map { it * 2 }.sum()
}
