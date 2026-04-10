package com.advanced.unittestgenerator.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * A ToolWindow factory that shows the visual Test Scenario Designer.
 */
class ScenarioDesignerToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val contentFactory = ContentFactory.getInstance()
        val panel = DesignerPanel()
        val content = contentFactory.createContent(panel, "Scenario Designer", false)
        toolWindow.contentManager.addContent(content)
    }
}

class DesignerPanel : JPanel() {
    init {
        layout = BorderLayout()
        
        val label = JLabel("<html><h3>Visual Test Scenario Designer</h3><p>Drag and drop components to build test cases visually.<br>(JCEF Web Browser placeholder)</p></html>", JLabel.CENTER)
        add(label, BorderLayout.CENTER)
        
        val buttonPanel = JPanel()
        val generateBtn = JButton("Generate Test from Diagram")
        generateBtn.addActionListener {
            // Trigger TestGenerationService from visual diagram JSON definition
        }
        buttonPanel.add(generateBtn)
        
        add(buttonPanel, BorderLayout.SOUTH)
    }
}
