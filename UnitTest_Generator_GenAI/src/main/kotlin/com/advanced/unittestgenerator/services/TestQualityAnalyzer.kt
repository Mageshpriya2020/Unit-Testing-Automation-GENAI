package com.advanced.unittestgenerator.services

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.util.PsiTreeUtil

@Service(Service.Level.PROJECT)
class TestQualityAnalyzer(private val project: Project) {

    /**
     * Scores a given test class out of 100 based on heuristics.
     */
    fun analyzeTestQuality(testClass: PsiClass): QualityReport {
        var score = 100
        val suggestions = mutableListOf<String>()

        val methods = testClass.methods.filter { it.hasAnnotation("org.junit.jupiter.api.Test") }
        
        if (methods.isEmpty()) {
            return QualityReport(0, listOf("No @Test methods found."))
        }

        // 1. Naming clarity
        val vagueNames = methods.filter { it.name == "test" || it.name.startsWith("test1") }
        if (vagueNames.isNotEmpty()) {
            score -= 10
            suggestions.add("Improve test naming clarity (e.g., 'given_when_then' or 'shouldReturnXWhenY').")
        }

        // 2. Assertion depth
        var totalAssertions = 0
        methods.forEach { method ->
            val asserts = PsiTreeUtil.findChildrenOfType(method, PsiMethodCallExpression::class.java)
                .filter { it.methodExpression.text.startsWith("assert") || it.methodExpression.text.startsWith("verify") }
            totalAssertions += asserts.size
        }

        if (totalAssertions == 0) {
            score -= 30
            suggestions.add("No assertions or Mockito verifications found. Add assertions to validate behavior.")
        } else if (totalAssertions < methods.size) {
            score -= 10
            suggestions.add("Low assertion density. Ensure each test validates outputs.")
        }

        score = score.coerceAtLeast(0)
        return QualityReport(score, suggestions)
    }
}

data class QualityReport(
    val score: Int,
    val suggestions: List<String>
)
