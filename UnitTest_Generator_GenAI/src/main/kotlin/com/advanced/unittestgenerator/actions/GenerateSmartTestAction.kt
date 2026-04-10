package com.advanced.unittestgenerator.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.util.PsiTreeUtil

class GenerateSmartTestAction : AnAction() {

    override fun getActionUpdateThread(): com.intellij.openapi.actionSystem.ActionUpdateThread {
        return com.intellij.openapi.actionSystem.ActionUpdateThread.BGT
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        val editor = e.getData(CommonDataKeys.EDITOR)
        val psiFile = e.getData(CommonDataKeys.PSI_FILE)

        // Enable the action only if we have a project, an editor, and a PSI file.
        e.presentation.isEnabledAndVisible = project != null && editor != null && psiFile != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project: Project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return

        val offset = editor.caretModel.offset
        val elementAtCaret: PsiElement? = psiFile.findElementAt(offset)

        if (elementAtCaret == null) {
            Messages.showInfoMessage("Please place the cursor inside a class or method.", "Advanced Unit Test Generator")
            return
        }

        val psiMethod = PsiTreeUtil.getParentOfType(elementAtCaret, PsiMethod::class.java)
        val psiClass = PsiTreeUtil.getParentOfType(elementAtCaret, PsiClass::class.java)

        val testGenerationService = project.getService(com.advanced.unittestgenerator.services.TestGenerationService::class.java)

        when {
            psiMethod != null && psiClass != null -> {
                com.intellij.openapi.progress.ProgressManager.getInstance().run(
                    object : com.intellij.openapi.progress.Task.Backgroundable(project, "Generating Test for ${psiMethod.name}", true) {
                        override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                            testGenerationService.generateTestForMethod(psiMethod, psiClass, psiFile)
                        }
                    }
                )
            }
            psiClass != null -> {
                testGenerationService.generateTestsForClass(psiClass, psiFile)
            }
            else -> {
                Messages.showInfoMessage("Could not identify a class or method at the cursor.", "Advanced Unit Test Generator")
            }
        }
    }
}
