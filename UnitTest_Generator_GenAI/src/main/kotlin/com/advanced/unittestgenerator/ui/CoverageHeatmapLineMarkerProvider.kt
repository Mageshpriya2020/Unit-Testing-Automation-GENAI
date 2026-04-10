package com.advanced.unittestgenerator.ui

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import com.intellij.util.PlatformIcons
import java.awt.event.MouseEvent

/**
 * Provides the visual heatmap overlay on the gutter and line background.
 * In a full implementation, this reads from parsed Jacoco .exec files.
 */
class CoverageHeatmapLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element !is com.intellij.psi.PsiIdentifier) return null
        val parent = element.parent
        if (parent !is PsiMethod || parent.nameIdentifier != element) {
            return null
        }

        // Mocking checking coverage - in a real scenario we ask the CoverageService
        val coveragePercent = (0..100).random()
        
        val icon = when {
            coveragePercent > 80 -> PlatformIcons.CHECK_ICON     // Covered
            coveragePercent > 40 -> PlatformIcons.WARNING_INTRODUCTION_ICON // Partially Covered
            else -> PlatformIcons.ERROR_INTRODUCTION_ICON        // Missed
        }

        val tooltip = "Test Coverage: $coveragePercent%"

        return LineMarkerInfo(
            element,
            element.textRange,
            icon,
            { tooltip },
            { _: MouseEvent, _: PsiElement ->
                // Click action (e.g., jump to test or open analyzer)
            },
            GutterIconRenderer.Alignment.LEFT,
            { "Coverage Analyzer" }
        )
    }
}
