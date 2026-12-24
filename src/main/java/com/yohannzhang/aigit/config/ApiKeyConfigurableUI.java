package com.yohannzhang.aigit.config;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.JBColor;
import com.intellij.ui.ToolbarDecorator;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBRadioButton;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextField;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;
import com.yohannzhang.aigit.constant.Constants;
import com.yohannzhang.aigit.service.AIService;
import com.yohannzhang.aigit.service.CommitMessageService;
import com.yohannzhang.aigit.util.ModelListFetcher;
import com.yohannzhang.aigit.util.PromptDialogUIUtil;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ApiKeyConfigurableUI {

    // 网格行号集中定义，避免新增行时和面板切换逻辑里的硬编码错位
    private static final int ROW_DSH_PATH = 3;
    private static final int ROW_DSH_REGISTRY = 4;
    private static final int ROW_DSH_VERSION = 5;
    private static final int ROW_DSH_RUNTIME_DIR = 6;
    private static final int ROW_DIRECT_CHAT = 7;
    private static final int ROW_LANGUAGE = 8;
    private static final int ROW_PROMPT_TYPE = 9;
    private static final int ROW_PROMPT_PANEL = 10;

    private JPanel mainPanel;
    private ComboBox<String> clientComboBox;
    private ComboBox<String> languageComboBox;

    private ComboBox<String> promptTypeComboBox;
    private JBTable customPromptsTable;
    private DefaultTableModel customPromptsTableModel;
    private JPanel customPromptPanel;
    private JPanel projectPromptPanel;

    private JButton configButton;
    private JButton fetchModelsButton;

    // dsh 可执行文件路径（留空自动探测）
    private final JBTextField dshPathField = new JBTextField();
    private final JButton dshPathBrowseButton = new JButton("...");
    private final JCheckBox directChatCheckBox = new JCheckBox();
    // 首次自动安装 dsh 运行时用到的配置
    private final JBTextField dshRegistryField = new JBTextField();
    private final JBTextField dshVersionField = new JBTextField();
    private final JBTextField dshRuntimeDirField = new JBTextField();
    private final JButton dshRuntimeDirBrowseButton = new JButton("...");

    // 拉取到的模型以单选按钮展示
    private JPanel modelRadioPanel;
    private JBScrollPane modelRadioScrollPane;
    private final ButtonGroup modelButtonGroup = new ButtonGroup();
    private final Map<String, JBRadioButton> modelRadioButtons = new HashMap<>();
    // 当前选中的模型
    private String selectedModule;

    // 记录当前选中的行
    private int SELECTED_ROW = 0;

    private JPanel clientPanel;

    public ApiKeyConfigurableUI() {
        initComponents();
        layoutComponents();
        setupListeners();
    }

    private void initComponents() {
        clientComboBox = new ComboBox<>(Constants.LLM_CLIENTS);
        languageComboBox = new ComboBox<>(Constants.languages);
        promptTypeComboBox = new ComboBox<>(Constants.getAllPromptTypes());
        applyComboBoxColors(clientComboBox);
        applyComboBoxColors(languageComboBox);
        applyComboBoxColors(promptTypeComboBox);
        customPromptsTableModel = new DefaultTableModel(new String[]{"Description", "Prompt"}, 0);
        customPromptsTable = new JBTable(customPromptsTableModel);

        // 设置 Description 列的首选宽度和最大宽度
        customPromptsTable.getColumnModel().getColumn(0).setPreferredWidth(150);
        customPromptsTable.getColumnModel().getColumn(0).setMaxWidth(200);

        // 设置 Prompt 列可以自由伸展
        customPromptsTable.getColumnModel().getColumn(1).setPreferredWidth(400);

        customPromptPanel = createCustomPromptPanel();
        projectPromptPanel = createProjectPromptPanel();

        configButton = new JButton(AllIcons.General.Settings);
        configButton.setToolTipText("Configure Module Settings");

        fetchModelsButton = new JButton(AllIcons.Actions.Refresh);
        fetchModelsButton.setToolTipText("Fetch available models");

        modelRadioPanel = new JPanel();
        modelRadioPanel.setLayout(new BoxLayout(modelRadioPanel, BoxLayout.Y_AXIS));
        modelRadioScrollPane = new JBScrollPane(modelRadioPanel);
        modelRadioScrollPane.setPreferredSize(new Dimension(200, 120));
        modelRadioScrollPane.getVerticalScrollBar().setUnitIncrement(16);

        // 创建包含Stream支持状态的面板
        clientPanel = new JPanel(new BorderLayout(5, 0));
        clientPanel.add(clientComboBox, BorderLayout.CENTER);

        // 添加Stream状态标签
        JLabel streamLabel = new JLabel();
        streamLabel.setForeground(JBColor.GRAY);
        clientPanel.add(streamLabel, BorderLayout.EAST);

        // 更新Stream状态显示
        updateStreamStatus(streamLabel, (String) clientComboBox.getSelectedItem());

        // 添加客户端选择监听器
        clientComboBox.addActionListener(e -> {
            String selectedClient = (String) clientComboBox.getSelectedItem();
            updateModuleList(selectedClient);
            updateStreamStatus(streamLabel, selectedClient);
        });

        // 初始化模块单选框
        updateModuleList((String) clientComboBox.getSelectedItem());
    }

    public void updateModuleSetting(String selectedClient) {
        updateModuleList(selectedClient);
//        updateStreamStatus(streamLabel, selectedClient);
    }

    private void layoutComponents() {
        mainPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = JBUI.insets(5);
        gbc.fill = GridBagConstraints.HORIZONTAL;

        addComponent(new JBLabel("LLM client:"), gbc, 0, 0, 0.0);
        addComponent(clientPanel, gbc, 1, 0, 1.0);

        JPanel moduleHeaderPanel = new JPanel(new BorderLayout(5, 0));
        moduleHeaderPanel.add(new JBLabel("Module:"), BorderLayout.WEST);

        JPanel moduleButtonPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        moduleButtonPanel.add(fetchModelsButton);
        moduleButtonPanel.add(configButton);
        moduleHeaderPanel.add(moduleButtonPanel, BorderLayout.EAST);

        // Module 行：左侧标题，右侧按钮；下一行是模型单选框列表
        gbc.gridx = 0;
        gbc.gridy = 1;
        gbc.gridwidth = 2;
        gbc.weightx = 1.0;
        mainPanel.add(moduleHeaderPanel, gbc);

        gbc.gridx = 0;
        gbc.gridy = 2;
        gbc.gridwidth = 2;
        gbc.weightx = 1.0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        mainPanel.add(modelRadioScrollPane, gbc);
        gbc.gridwidth = 1;

        // dsh 可执行文件路径：Windows 桌面版需要手动指定
        addComponent(new JBLabel("dsh path:"), gbc, 0, ROW_DSH_PATH, 0.0);
        JPanel dshPathPanel = new JPanel(new BorderLayout(5, 0));
        dshPathField.getEmptyText().setText("留空自动探测，例如 C:\\Users\\me\\AppData\\Local\\Programs\\dsh\\dsh.exe");
        dshPathBrowseButton.addActionListener(e -> chooseDshPath());
        dshPathPanel.add(dshPathField, BorderLayout.CENTER);
        dshPathPanel.add(dshPathBrowseButton, BorderLayout.EAST);
        addComponent(dshPathPanel, gbc, 1, ROW_DSH_PATH, 1.0);

        // 首次使用自动安装 dsh 运行时：npm 源、版本、安装目录
        addComponent(new JBLabel("dsh npm registry:"), gbc, 0, ROW_DSH_REGISTRY, 0.0);
        dshRegistryField.getEmptyText().setText("留空用系统 npm 源，例如 http://npm.internal/repository/npm/");
        addComponent(dshRegistryField, gbc, 1, ROW_DSH_REGISTRY, 1.0);

        addComponent(new JBLabel("dsh version:"), gbc, 0, ROW_DSH_VERSION, 0.0);
        dshVersionField.getEmptyText().setText("留空安装最新版，例如 0.1.5-rc.1");
        addComponent(dshVersionField, gbc, 1, ROW_DSH_VERSION, 1.0);

        addComponent(new JBLabel("dsh runtime dir:"), gbc, 0, ROW_DSH_RUNTIME_DIR, 0.0);
        JPanel runtimeDirPanel = new JPanel(new BorderLayout(5, 0));
        dshRuntimeDirField.getEmptyText().setText("留空使用 ~/.aicodemaster/runtime");
        dshRuntimeDirBrowseButton.addActionListener(e -> chooseDshRuntimeDir());
        runtimeDirPanel.add(dshRuntimeDirField, BorderLayout.CENTER);
        runtimeDirPanel.add(dshRuntimeDirBrowseButton, BorderLayout.EAST);
        addComponent(runtimeDirPanel, gbc, 1, ROW_DSH_RUNTIME_DIR, 1.0);

        // 对话是否直连模型（真正流式），关闭则使用 dsh agent
        directChatCheckBox.setText("对话直连模型（真流式 + 内置文件/命令工具）");
        addComponent(directChatCheckBox, gbc, 0, ROW_DIRECT_CHAT, 1.0);

        addComponent(new JBLabel("Language:"), gbc, 0, ROW_LANGUAGE, 0.0);
        addComponent(languageComboBox, gbc, 1, ROW_LANGUAGE, 1.0);

        addComponent(new JBLabel("Prompt type:"), gbc, 0, ROW_PROMPT_TYPE, 0.0);
        addComponent(promptTypeComboBox, gbc, 1, ROW_PROMPT_TYPE, 1.0);

        gbc.gridx = 0;
        gbc.gridy = ROW_PROMPT_PANEL;
        gbc.gridwidth = 2;
        gbc.weightx = 1.0;
        gbc.weighty = 1.0;
        gbc.fill = GridBagConstraints.BOTH;
        mainPanel.add(customPromptPanel, gbc);

        promptTypeComboBox.addActionListener(e -> updatePromptPanelVisibility());
    }

    private void addComponent(Component component, GridBagConstraints gbc, int gridx, int gridy, double weightx) {
        gbc.gridx = gridx;
        gbc.gridy = gridy;
        gbc.weightx = weightx;
        mainPanel.add(component, gbc);
    }

    /**
     * 选择 dsh 可执行文件
     */
    private void chooseDshPath() {
        FileChooserDescriptor descriptor = new FileChooserDescriptor(true, false, false, false, false, false)
                .withTitle("选择 dsh 可执行文件")
                .withFileFilter(file -> !file.isDirectory());
        VirtualFile[] files = FileChooser.chooseFiles(descriptor, null, null);
        if (files.length > 0) {
            dshPathField.setText(files[0].getPath());
        }
    }

    public String getDshPath() {
        return dshPathField.getText() == null ? "" : dshPathField.getText().trim();
    }

    public void setDshPath(String path) {
        dshPathField.setText(path == null ? "" : path);
    }

    /**
     * 选择 dsh 运行时的安装目录
     */
    private void chooseDshRuntimeDir() {
        FileChooserDescriptor descriptor = new FileChooserDescriptor(false, true, false, false, false, false)
                .withTitle("选择 dsh 运行时安装目录");
        VirtualFile[] files = FileChooser.chooseFiles(descriptor, null, null);
        if (files.length > 0) {
            dshRuntimeDirField.setText(files[0].getPath());
        }
    }

    public String getDshRegistry() {
        return dshRegistryField.getText() == null ? "" : dshRegistryField.getText().trim();
    }

    public void setDshRegistry(String registry) {
        dshRegistryField.setText(registry == null ? "" : registry);
    }

    public String getDshVersion() {
        return dshVersionField.getText() == null ? "" : dshVersionField.getText().trim();
    }

    public void setDshVersion(String version) {
        dshVersionField.setText(version == null ? "" : version);
    }

    public String getDshRuntimeDir() {
        return dshRuntimeDirField.getText() == null ? "" : dshRuntimeDirField.getText().trim();
    }

    public void setDshRuntimeDir(String dir) {
        dshRuntimeDirField.setText(dir == null ? "" : dir);
    }

    public boolean isDirectChat() {
        return directChatCheckBox.isSelected();
    }

    public void setDirectChat(boolean direct) {
        directChatCheckBox.setSelected(direct);
    }

    private JPanel createCustomPromptPanel() {
        JPanel panel = new JPanel(new BorderLayout());

        // 创建一个包含原有 infoLabel 和新超链接的面板
        JPanel labelPanel = new JPanel(new BorderLayout());
        labelPanel.setBorder(JBUI.Borders.empty(0, 0, 5, 0)); // 添加底部间距

        JBLabel infoLabel = new JBLabel(
                "Select a prompt from the table below to use it as your commit message template.");
        infoLabel.setFont(infoLabel.getFont().deriveFont(Font.PLAIN, 12));
        infoLabel.setForeground(JBColor.GRAY);
        labelPanel.add(infoLabel, BorderLayout.WEST);

//        JLabel linkLabel = new JLabel(
//                "<html><a href='https://github.com/HMYDK/AIGitCommit/discussions/23'>More Prompts ↗</a></html>");
//        linkLabel.setCursor(new Cursor(Cursor.HAND_CURSOR));
//        linkLabel.addMouseListener(new MouseAdapter() {
//            @Override
//            public void mouseClicked(MouseEvent e) {
//                try {
//                    Desktop.getDesktop().browse(new URI("https://github.com/HMYDK/AIGitCommit/discussions/23"));
//                } catch (Exception ex) {
//                    ex.printStackTrace();
//                }
//            }
//        });
//        labelPanel.add(linkLabel, BorderLayout.EAST);

        panel.add(labelPanel, BorderLayout.NORTH);

        // 创建表格面板
        JPanel customPromptsPanel = ToolbarDecorator.createDecorator(customPromptsTable)
                .setAddAction(button -> addCustomPrompt())
                .setRemoveAction(button -> removeCustomPrompt())
                .setEditAction(button -> editCustomPrompt(customPromptsTable.getSelectedRow()))
                .createPanel();
        panel.add(customPromptsPanel, BorderLayout.CENTER);

        // 添加表格选择监听器
        customPromptsTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                SELECTED_ROW = Math.max(customPromptsTable.getSelectedRow(), 0);
            }
        });

        return panel;
    }

    private JPanel createProjectPromptPanel() {
        JPanel panel = new JPanel(new BorderLayout());
        JLabel infoLabel = new JLabel(
                "Using project-specific prompt from '" + Constants.PROJECT_PROMPT_FILE_NAME + "' in the project root.");
        infoLabel.setFont(infoLabel.getFont().deriveFont(Font.PLAIN, 12));
        infoLabel.setForeground(JBColor.GRAY);
        panel.add(infoLabel, BorderLayout.CENTER);
        return panel;
    }

    private void updatePromptPanelVisibility() {
        String selectedPromptType = (String) promptTypeComboBox.getSelectedItem();
        if (Constants.CUSTOM_PROMPT.equals(selectedPromptType)) {
            mainPanel.remove(projectPromptPanel);
            GridBagConstraints gbc = new GridBagConstraints();
            gbc.gridx = 0;
            gbc.gridy = ROW_PROMPT_PANEL;
            gbc.gridwidth = 2;
            gbc.weightx = 1.0;
            gbc.weighty = 1.0;
            gbc.fill = GridBagConstraints.BOTH;
            mainPanel.add(customPromptPanel, gbc);
        } else {
            mainPanel.remove(customPromptPanel);
            GridBagConstraints gbc = new GridBagConstraints();
            gbc.gridx = 0;
            gbc.gridy = ROW_PROMPT_PANEL;
            gbc.gridwidth = 2;
            gbc.weightx = 1.0;
            gbc.weighty = 0.0;
            gbc.fill = GridBagConstraints.HORIZONTAL;
            mainPanel.add(projectPromptPanel, gbc);
        }
        mainPanel.revalidate();
        mainPanel.repaint();
    }

    private void addCustomPrompt() {
        PromptDialogUIUtil.PromptDialogUI promptDialogUI = PromptDialogUIUtil.showPromptDialog(true, null, null);

        SwingUtilities.invokeLater(() -> {
            UIManager.put("OptionPane.okButtonText", "OK");
            UIManager.put("OptionPane.cancelButtonText", "Cancel");
            JOptionPane optionPane = new JOptionPane(promptDialogUI.getPanel(), JOptionPane.PLAIN_MESSAGE,
                    JOptionPane.OK_CANCEL_OPTION);
            JDialog dialog = optionPane.createDialog(mainPanel, "Add Prompt");
            dialog.setVisible(true);

            int result = (Integer) optionPane.getValue();
            if (result == JOptionPane.OK_OPTION) {
                String description = promptDialogUI.getDescriptionField().getText().trim();
                String content = promptDialogUI.getContentArea().getText().trim();
                if (!description.isEmpty() && !content.isEmpty()) {
                    customPromptsTableModel.addRow(new Object[]{description, content});
                }
            }
        });
    }

    private void removeCustomPrompt() {
        ApplicationManager.getApplication().invokeLater(() -> {
            int selectedRow = customPromptsTable.getSelectedRow();
            if (selectedRow != -1) {
                int result = Messages.showYesNoDialog(
                        "Are you sure you want to delete this custom prompt?",
                        "Confirm Deletion",
                        Messages.getQuestionIcon()
                );
                if (result == Messages.YES) {
                    customPromptsTableModel.removeRow(selectedRow);
                }
            }
        });
    }

    private void editCustomPrompt(int row) {
        SwingUtilities.invokeLater(() -> {
            String description = (String) customPromptsTableModel.getValueAt(row, 0);
            String content = (String) customPromptsTableModel.getValueAt(row, 1);

            ApplicationManager.getApplication().invokeAndWait(() -> {
                PromptDialogUIUtil.PromptDialogUI promptDialogUI = PromptDialogUIUtil.showPromptDialog(false, description,
                        content);

                UIManager.put("OptionPane.okButtonText", "OK");
                UIManager.put("OptionPane.cancelButtonText", "Cancel");

                int result = JOptionPane.showConfirmDialog(mainPanel, promptDialogUI.getPanel(), "Update Your Prompt",
                        JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);

                if (result == JOptionPane.OK_OPTION) {
                    String newDescription = promptDialogUI.getDescriptionField().getText().trim();
                    String newContent = promptDialogUI.getContentArea().getText().trim();
                    if (!newDescription.isEmpty() && !newContent.isEmpty()) {
                        customPromptsTableModel.setValueAt(newDescription, row, 0);
                        customPromptsTableModel.setValueAt(newContent, row, 1);
                    }
                }
            }, ModalityState.defaultModalityState());
        });
    }

    private void setupListeners() {
        configButton.addActionListener(e -> showModuleConfigDialog());
        fetchModelsButton.addActionListener(e -> fetchAvailableModels());
    }

    private void fetchAvailableModels() {
        String selectedClient = (String) clientComboBox.getSelectedItem();
        ApiKeySettings.ModuleConfig moduleConfig = ApiKeySettings.getInstance().getModuleConfigs().get(selectedClient);
        if (moduleConfig == null || StringUtils.isEmpty(moduleConfig.getUrl())) {
            Messages.showWarningDialog("Please configure the URL before fetching models.", "Fetch Models");
            return;
        }

        ProgressManager.getInstance().run(new Task.Modal(null, "Fetching Available Models", false) {
            private List<String> models;
            private Exception error;

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setIndeterminate(true);
                indicator.setText("Fetching models from " + selectedClient + "...");
                try {
                    models = ModelListFetcher.fetchModels(selectedClient, moduleConfig.getUrl(),
                            moduleConfig.getApiKey());
                } catch (Exception e) {
                    error = e;
                }
            }

            @Override
            public void onSuccess() {
                if (error != null) {
                    Messages.showErrorDialog("Failed to fetch models: " + error.getMessage(), "Fetch Models");
                    return;
                }
                renderModels(models, selectedModule);
            }
        });
    }

    /**
     * 按客户端重建模型单选框（默认模型 + 自定义模型）
     */
    private void updateModuleList(String client) {
        List<String> modules = new ArrayList<>(List.of(ApiKeySettings.getInstance().getModulesForClient(client)));
        renderModels(modules, selectedModule);
    }

    /**
     * 把模型列表渲染成单选框，preferredModel 在列表中则选中它，否则选中第一个
     */
    private void renderModels(List<String> models, String preferredModel) {
        modelButtonGroup.clearSelection();
        modelRadioButtons.clear();
        modelRadioPanel.removeAll();
        selectedModule = null;

        if (models != null && !models.isEmpty()) {
            for (String model : models) {
                JBRadioButton radioButton = createRadioButton(model);
                modelRadioButtons.put(model, radioButton);
                modelRadioPanel.add(radioButton);
            }
            String selection = preferredModel != null && modelRadioButtons.containsKey(preferredModel)
                    ? preferredModel
                    : models.get(0);
            selectRadio(selection);
        }

        modelRadioPanel.revalidate();
        modelRadioPanel.repaint();
    }

    private JBRadioButton createRadioButton(String model) {
        JBRadioButton radioButton = new JBRadioButton(model);
        radioButton.setOpaque(false);
        radioButton.addActionListener(e -> selectedModule = model);
        modelButtonGroup.add(radioButton);
        return radioButton;
    }

    private void selectRadio(String model) {
        JBRadioButton radioButton = modelRadioButtons.get(model);
        if (radioButton == null) {
            radioButton = createRadioButton(model);
            modelRadioButtons.put(model, radioButton);
            modelRadioPanel.add(radioButton, 0);
        }
        radioButton.setSelected(true);
        selectedModule = model;
    }

    public String getSelectedModule() {
        return selectedModule;
    }

    public void setSelectedModule(String module) {
        if (StringUtils.isEmpty(module)) {
            return;
        }
        selectRadio(module);
        modelRadioPanel.revalidate();
        modelRadioPanel.repaint();
    }

    private void applyComboBoxColors(JComboBox<String> comboBox) {
        Color background = UIManager.getColor("ComboBox.background") != null
                ? UIManager.getColor("ComboBox.background")
                : UIManager.getColor("TextField.background");
        Color foreground = UIManager.getColor("ComboBox.foreground") != null
                ? UIManager.getColor("ComboBox.foreground")
                : UIManager.getColor("TextField.foreground");
        if (background == null) {
            background = JBColor.PanelBackground;
        }
        if (foreground == null) {
            foreground = JBColor.foreground();
        }

        comboBox.setBackground(background);
        comboBox.setForeground(foreground);
        comboBox.setOpaque(true);

        Component editorComponent = comboBox.getEditor().getEditorComponent();
        if (editorComponent != null) {
            editorComponent.setBackground(background);
            editorComponent.setForeground(foreground);
            if (editorComponent instanceof JTextField textField) {
                textField.setCaretColor(foreground);
                textField.setOpaque(true);
            }
        }
    }

    private void showModuleConfigDialog() {
        String selectedClient = (String) clientComboBox.getSelectedItem();

        ModuleConfigDialog dialog = new ModuleConfigDialog(
                mainPanel,
                selectedClient,
                selectedModule);
        dialog.show();
    }

    public JPanel getMainPanel() {
        return mainPanel;
    }

    public ComboBox<String> getLanguageComboBox() {
        return languageComboBox;
    }

    public JBTable getCustomPromptsTable() {
        return customPromptsTable;
    }

    public DefaultTableModel getCustomPromptsTableModel() {
        return customPromptsTableModel;
    }

    public int getSELECTED_ROW() {
        return SELECTED_ROW;
    }

    public ComboBox<String> getPromptTypeComboBox() {
        return promptTypeComboBox;
    }

    public void setPromptTypeComboBox(ComboBox<String> promptTypeComboBox) {
        this.promptTypeComboBox = promptTypeComboBox;
    }

    public JComboBox<String> getClientComboBox() {
        return clientComboBox;
    }

    public void updateStreamStatus(JLabel streamLabel, String selectedClient) {
        AIService aiService = CommitMessageService.getAIService(selectedClient);
        boolean supportsStream = aiService.generateByStream();
        streamLabel.setText(supportsStream ? "(Supports Stream)" : "(No Stream)");
        streamLabel.setForeground(supportsStream ? new JBColor(new Color(0, 128, 0), new Color(0, 128, 0))
                : JBColor.GRAY);
    }
}
