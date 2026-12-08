// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.kotlin.j2k.postProcessings

import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.asTextRange
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiComment
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.createSmartPointer
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.components.resolveToSymbol
import org.jetbrains.kotlin.analysis.api.expressions.expressionType
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.analysis.api.symbols.KaJavaFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaLocalVariableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaErrorType
import org.jetbrains.kotlin.analysis.api.types.hasFlexibleNullability
import org.jetbrains.kotlin.analysis.api.types.isMarkedNullable
import org.jetbrains.kotlin.analysis.api.types.semanticallyEquals
import org.jetbrains.kotlin.analysis.api.types.withNullability
import org.jetbrains.kotlin.idea.base.codeInsight.KotlinNameSuggester
import org.jetbrains.kotlin.idea.base.psi.isNullExpression
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.j2k.ConverterContext
import org.jetbrains.kotlin.j2k.FileBasedPostProcessing
import org.jetbrains.kotlin.j2k.PostProcessingApplier
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.anyDescendantOfType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

internal class IntroduceStableFieldSnapshotProcessing : FileBasedPostProcessing() {
    override fun computeApplier(
        file: KtFile,
        allFiles: List<KtFile>,
        rangeMarker: RangeMarker?,
        converterContext: ConverterContext
    ): PostProcessingApplier {
        val range = if (rangeMarker == null) file.textRange else rangeMarker.asTextRange ?: return Applier(emptyList())
        val candidates = file.collectDescendantsOfType<KtIfExpression>(
            canGoInside = { rangeMarker == null || range.intersects(it.textRange) }
        ) { expression ->
            expression.parent is KtBlockExpression && expression.`else` == null && range.contains(expression.textRange)
        }.mapNotNull { expression ->
            val condition = expression.condition ?: return@mapNotNull null
            val body = expression.then as? KtBlockExpression ?: return@mapNotNull null
            val fieldRead = condition.leadingNonNullCheck() ?: return@mapNotNull null
            if (fieldRead.anyDescendantOfType<PsiComment>()) return@mapNotNull null
            val assertions = (condition.assertions() + body.assertions()).filterNot {
                it.anyDescendantOfType<PsiComment>()
            }
            if (assertions.size < 2) return@mapNotNull null
            Candidate(expression, fieldRead, assertions)
        }
        if (candidates.isEmpty()) return Applier(emptyList())

        val usedNames = file.collectDescendantsOfType<KtNameReferenceExpression>().mapTo(mutableSetOf()) { it.getReferencedName() }
        file.collectDescendantsOfType<KtNamedDeclaration>().mapNotNullTo(usedNames) { it.name }
        return analyze(file) {
            Applier(candidates.mapNotNull { candidate ->
                ProgressManager.checkCanceled()
                candidate.snapshot(usedNames)
            })
        }
    }

    private tailrec fun KtExpression.leadingNonNullCheck(): KtExpression? {
        val binary = KtPsiUtil.deparenthesize(this) as? KtBinaryExpression ?: return null
        return when (binary.operationToken) {
            KtTokens.ANDAND -> binary.left?.leadingNonNullCheck()
            KtTokens.EXCLEQ -> binary.left?.takeIf { binary.right.isNullExpression() }
            else -> null
        }
    }

    private fun KtExpression.assertions(): List<KtPostfixExpression> = collectDescendantsOfType(
        canGoInside = { it !is KtDeclarationWithBody && it !is KtClassOrObject && it !is KtIfExpression }
    ) { it.operationToken == KtTokens.EXCLEXCL }

    private data class Candidate(val expression: KtIfExpression, val read: KtExpression, val assertions: List<KtPostfixExpression>)

    context(_: KaSession)
    private fun Candidate.snapshot(usedNames: MutableSet<String>): Snapshot? {
        val fieldRead = read.stableFieldRead() ?: return null
        val type = read.expressionType as? KaClassType ?: return null
        if (type is KaErrorType || !type.isMarkedNullable || type.hasFlexibleNullability ||
            type.qualifiers.any { it.typeArguments.isNotEmpty() }
        ) return null
        val nonNullType = type.withNullability(false)
        val sameFieldAssertions = assertions.filter { it.baseExpression?.stableFieldRead() == fieldRead }
        if (sameFieldAssertions.size < 2) return null
        if (sameFieldAssertions.any { it.expressionType?.semanticallyEquals(nonNullType) != true }) return null

        val fieldName = fieldRead.field.name.asString()
        if (fieldName.any { !it.isLetterOrDigit() && it != '_' }) return null
        val name = KotlinNameSuggester.suggestNameByName("current" + fieldName.replaceFirstChar { it.uppercaseChar() }) { it !in usedNames }
        if (!usedNames.add(name)) return null
        return Snapshot(
            expression.createSmartPointer(),
            read.createSmartPointer(),
            sameFieldAssertions.map { it.createSmartPointer() },
            name
        )
    }

    private data class FieldRead(val field: KaJavaFieldSymbol, val receiver: KaSymbol?)

    context(_: KaSession)
    private fun KtExpression.stableFieldRead(): FieldRead? {
        val reference = when (this) {
            is KtDotQualifiedExpression -> selectorExpression as? KtNameReferenceExpression ?: return null
            is KtNameReferenceExpression -> this
            else -> return null
        }
        val field = reference.mainReference.resolveToSymbol() as? KaJavaFieldSymbol ?: return null
        if (!field.isVal || field.isStatic) return null

        val receiver = if (this is KtDotQualifiedExpression) {
            val symbol = (receiverExpression as? KtNameReferenceExpression)?.mainReference?.resolveToSymbol()
            when (symbol) {
                is KaValueParameterSymbol -> symbol
                is KaLocalVariableSymbol -> symbol.takeIf { it.isVal } ?: return null
                else -> return null
            }
        } else null
        return FieldRead(field, receiver)
    }

    private data class Snapshot(
        val expression: SmartPsiElementPointer<KtIfExpression>,
        val guardedRead: SmartPsiElementPointer<KtExpression>,
        val assertions: List<SmartPsiElementPointer<KtPostfixExpression>>,
        val name: String
    ) {
        fun apply() {
            val statement = expression.element ?: return
            val block = statement.parent as? KtBlockExpression ?: return
            val read = guardedRead.element ?: return
            val assertedReads = assertions.map { it.element ?: return }
            val factory = KtPsiFactory(statement.project)
            val inserted = block.addBefore(factory.createProperty("val $name = ${read.text}"), statement)
            block.addAfter(factory.createNewLine(), inserted)
            read.replace(factory.createExpression(name))
            for (assertion in assertedReads) {
                assertion.replace(factory.createExpression(name))
            }
        }
    }

    private class Applier(private val edits: List<Snapshot>) : PostProcessingApplier {
        override fun apply() {
            for (edit in edits) {
                edit.apply()
            }
        }
    }
}
