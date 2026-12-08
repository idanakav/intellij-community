// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package org.jetbrains.kotlin.j2k.k2

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.testFramework.PsiTestUtil
import org.jetbrains.kotlin.idea.test.KotlinLightCodeInsightFixtureTestCase
import org.jetbrains.kotlin.j2k.JavaToKotlinService
import java.io.File
import javax.tools.ToolProvider

class JavaToKotlinServiceTest : KotlinLightCodeInsightFixtureTestCase() {

    fun testConvertReportsTheFilesTheExternalUsagePassRewrote() {
        // A Kotlin caller of a Java getter is rewritten to property access when the getter becomes a property, so
        // the call edits a file the caller never named. Reporting only a boolean would hide it.
        myFixture.addFileToProject("Caller.kt", "fun use(m: Model) = m.getName()")
        val javaFile = myFixture.addFileToProject("Model.java", """
            public class Model {
                private String name = "x";
                public String getName() { return name; }
            }
        """.trimIndent()) as PsiJavaFile

        (val failed, val externalUsageFiles) = runWithModalProgressBlocking(project, "") {
            project.service<JavaToKotlinService>().convert(listOf(javaFile), module)
        }

        assertEmpty(failed)
        val rewritten = externalUsageFiles.map { it.name }
        assertContainsElements(rewritten, "Caller.kt")
        assertFalse("Converted files must not be reported as external", rewritten.contains("Model.kt"))
    }

    fun testConvertReportsNoExternalFilesWhenNothingReferencesTheConvertedCode() {
        val javaFile = myFixture.addFileToProject("Lonely.java", "public class Lonely {}") as PsiJavaFile

        (val failed, val externalUsageFiles) = runWithModalProgressBlocking(project, "") {
            project.service<JavaToKotlinService>().convert(listOf(javaFile), module)
        }

        assertEmpty(failed)
        assertEmpty(externalUsageFiles)
    }

    fun testSnapshotOfNullableFinalJavaField() {
        val library = FileUtil.createTempDirectory("j2kJavaFields", null)
        Disposer.register(testRootDisposable) { FileUtil.delete(library) }
        val source = File(library, "Fields.java").apply {
            writeText("""
                package dependency;
                import org.jetbrains.annotations.Nullable;
                public class Fields {
                    @Nullable public final String stable;
                    @Nullable public String mutable;
                    public Fields(@Nullable String value) {
                        stable = value;
                        mutable = value;
                    }
                }
            """.trimIndent())
        }
        val annotation = File(library, "Nullable.java").apply {
            writeText("package org.jetbrains.annotations; public @interface Nullable {}")
        }
        val classes = File(library, "classes")
        assertEquals(
            0,
            ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.path, source.path, annotation.path),
        )
        PsiTestUtil.addLibrary(module, classes.path)

        val javaFile = myFixture.addFileToProject("Reads.java", """
            import dependency.Fields;
            public class Reads {
                public void stable(Fields fields) {
                    if (fields.stable != null && fields.stable.length() > 0) {
                        System.out.println(fields.stable.length());
                    }
                }
                public void mutable(Fields fields) {
                    if (fields.mutable != null && fields.mutable.length() > 0) {
                        System.out.println(fields.mutable.length());
                    }
                }
                public void differentReceivers(Fields fields, Fields other) {
                    if (fields.stable != null && fields.stable.length() > 0) {
                        System.out.println(other.stable.length());
                    }
                }
            }
        """.trimIndent())
        val result = runWithModalProgressBlocking(project, "") {
            project.service<JavaToKotlinService>().convert(listOf(javaFile as PsiJavaFile), module)
        }
        assertEmpty(result.failed)
        val kotlin = PsiManager.getInstance(project).findFile(result.converted.single().kotlinFile)!!
        assertEquals(
            """
                import dependency.Fields

                class Reads {
                    fun stable(fields: Fields) {
                        val currentStable = fields.stable
                        if (currentStable != null && currentStable.length > 0) {
                            println(currentStable.length)
                        }
                    }

                    fun mutable(fields: Fields) {
                        if (fields.mutable != null && fields.mutable!!.length > 0) {
                            println(fields.mutable!!.length)
                        }
                    }

                    fun differentReceivers(fields: Fields, other: Fields) {
                        if (fields.stable != null && fields.stable!!.length > 0) {
                            println(other.stable!!.length)
                        }
                    }
                }
            """.trimIndent(),
            kotlin.text.trimEnd(),
        )
    }

}
