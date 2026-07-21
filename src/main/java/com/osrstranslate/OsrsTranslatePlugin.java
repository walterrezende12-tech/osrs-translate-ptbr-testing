package com.osrstranslate;

import com.google.inject.Provides;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Actor;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.MessageNode;
import net.runelite.api.Menu;
import net.runelite.api.MenuEntry;
import net.runelite.api.NPC;
import net.runelite.api.events.BeforeRender;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.OverheadTextChanged;
import net.runelite.api.events.PostMenuSort;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.api.widgets.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;

import javax.inject.Inject;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@PluginDescriptor(
    name = "OSRS Translate PT-BR",
    description = "Traduz dialogos do OSRS para Portugues Brasileiro",
    tags = {"translate", "portuguese", "ptbr"}
)
public class OsrsTranslatePlugin extends Plugin {
    private static final int CHATBOX_UNIVERSE = 162;
    private static final int DIALOG_MESSAGE = 229;
    private static final int CHAT_OVERLAY = 263;
    private static final int PLAYER_DESIGN = 679;
    private static final int TUTORIAL_PLAYER_EXPERIENCE = 929;
    private static final int TUTORIAL_DISPLAY_NAME = 558;
    private static final int ITEM_PREVIEW = 203;
    private static final int SKILL_GUIDE = 214;
    private static final int BOOKS_NOTES = 680;
    private static final int QUEST_SCROLL = 153;
    private static final int QUEST_JOURNAL_MINIMAP = 782;
    private static final int QUEST_JOURNAL = 119;
    private static final int WELCOME_SCREEN = 378;
    private static final int SETTINGS = 134;
    private static final int MACRO_MIME_EMOTES = 188;
    private static final int CRAFTING_GOLD = 446;
    private static final int TOPLEVEL_OSRS_STRETCH = 161;
    private static final long LOGIN_INSPECTION_WINDOW_MS = 30_000L;
    private static final int LOGIN_GROUP_SCAN_LIMIT = 900;
    private static final int LOGIN_CHILD_SCAN_LIMIT = 200;

    private static final int[] DIALOG_INTERFACES = {
        InterfaceID.DIALOG_NPC,
        InterfaceID.DIALOG_PLAYER,
        InterfaceID.DIALOG_OPTION,
        InterfaceID.DIALOG_SPRITE,
    };

    private static final int[] MAIN_TEXT_INTERFACES = {
        InterfaceID.LEVEL_UP,
        DIALOG_MESSAGE,
    };

    private static final int[] QUEST_INTERFACES = {
        QUEST_SCROLL,
        QUEST_JOURNAL_MINIMAP,
        QUEST_JOURNAL,
    };

    private static final int[] ITEM_INTERFACES = {
        ITEM_PREVIEW,
        BOOKS_NOTES,
    };

    private static final int[] SETTINGS_INTERFACES = {
        SETTINGS,
        TOPLEVEL_OSRS_STRETCH,
    };

    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern BR_TAG = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern START_TAGS = Pattern.compile("^(<str>|<col=[^>]+>)+");
    private static final Set<String> TRIVIAL_TRANSLATED_MENU_OPTIONS = Set.of(
        "Caminhe aqui",
        "Cancelar",
        "Continuar"
    );
    @Inject private Client client;
    @Inject private ClientThread clientThread;
    @Inject private OsrsTranslateConfig config;
    private final ExaminePluginBridge examinePluginBridge = new ExaminePluginBridge();
    private final TranslationRepository translationRepository = new TranslationRepository();
    private final WelcomeTranslationService welcomeTranslationService = new WelcomeTranslationService();
    private volatile TranslationState translationState = TranslationState.empty();

    private boolean skillGuideOpen;
    private boolean skillGuideNeedsTranslation;
    private String lastTutorialPlayerExperienceSnapshot = "";
    private String lastChatboxUniverseSnapshot = "";
    private String lastChatOverlaySnapshot = "";
    private ScheduledExecutorService reloadScheduler;
    private long loginInspectionDeadline;
    private final Set<Integer> inspectedLoginGroups = new HashSet<>();
    private final Set<Integer> loginInterfaceGroups = new HashSet<>();

    @Override
    protected void startUp() {
        log.info("[OsrsTranslatePlugin] startUp() chamado!");
        translationRepository.configureHotReloadFiles(getClass());
        translationState = translationRepository.loadState(getClass());
        startHotReloadWatcher();
    }

    @Override
    protected void shutDown() {
        log.info("[OsrsTranslatePlugin] shutDown() chamado!");
        if (reloadScheduler != null) {
            reloadScheduler.shutdownNow();
            reloadScheduler = null;
        }
        translationState = TranslationState.empty();
        skillGuideOpen = false;
        skillGuideNeedsTranslation = false;
        lastTutorialPlayerExperienceSnapshot = "";
        lastChatboxUniverseSnapshot = "";
        lastChatOverlaySnapshot = "";
        loginInspectionDeadline = 0L;
        inspectedLoginGroups.clear();
        loginInterfaceGroups.clear();
    }

    private void startHotReloadWatcher() {
        if (reloadScheduler != null) {
            reloadScheduler.shutdownNow();
        }

        reloadScheduler = Executors.newSingleThreadScheduledExecutor();
        reloadScheduler.scheduleWithFixedDelay(() -> {
            try {
                TranslationState reloadedState = translationRepository.reloadIfChanged(getClass());
                if (reloadedState != null) {
                    translationState = reloadedState;
                    log.info("Hot-reload: traducoes recarregadas");
                    if (skillGuideOpen) {
                        skillGuideNeedsTranslation = true;
                        log.info("Hot-reload: forcando re-traducao do Skill Guide");
                    }
                }
            } catch (Exception e) {
                log.warn("Erro no hot-reload", e);
            }
        }, 2, 2, TimeUnit.SECONDS);
    }

    @Subscribe
    public void onWidgetLoaded(WidgetLoaded event) {
        int groupId = event.getGroupId();
        log.info("[WidgetLoaded] groupId={}", groupId);

        if (config.enableWelcome() && isLoginScreenState()) {
            loginInspectionDeadline = System.currentTimeMillis() + LOGIN_INSPECTION_WINDOW_MS;
            loginInterfaceGroups.add(groupId);
            inspectLoginGroup(groupId);
            scheduleTranslation(groupId);
            return;
        }

        if (config.enableDialogues() && contains(DIALOG_INTERFACES, groupId)) {
            scheduleTranslation(groupId);
            return;
        }

        if (contains(MAIN_TEXT_INTERFACES, groupId)) {
            scheduleTranslation(groupId);
            return;
        }

        if (config.enableGameMessages() && groupId == CHAT_OVERLAY) {
            scheduleTranslation(groupId);
            return;
        }

        if (config.enableMenuEntries()
            && (groupId == PLAYER_DESIGN
                || groupId == TUTORIAL_PLAYER_EXPERIENCE
                || groupId == TUTORIAL_DISPLAY_NAME
                || groupId == MACRO_MIME_EMOTES
                || groupId == CRAFTING_GOLD)) {
            scheduleTranslation(groupId);
            return;
        }

        if (config.enableQuestJournal() && contains(QUEST_INTERFACES, groupId)) {
            scheduleTranslation(groupId);
            return;
        }

        if (config.enableItems() && contains(ITEM_INTERFACES, groupId)) {
            scheduleTranslation(groupId);
            return;
        }

        if (config.enableWelcome() && groupId == WELCOME_SCREEN) {
            scheduleTranslation(groupId);
            return;
        }

        if (config.enableSkillGuide() && groupId == SKILL_GUIDE) {
            skillGuideOpen = true;
            skillGuideNeedsTranslation = true;
            translateInterface(SKILL_GUIDE);
        }

        if (config.enableSettings() && contains(SETTINGS_INTERFACES, groupId)) {
            scheduleTranslation(groupId);
        }
    }

    private boolean contains(int[] values, int target) {
        for (int value : values) {
            if (value == target) {
                return true;
            }
        }
        return false;
    }

    private void scheduleTranslation(int interfaceId) {
        QuestHelperCompat.scheduleDialogTranslation(clientThread, interfaceId, () -> translateInterface(interfaceId));
    }

    private boolean isLoginScreenState() {
        GameState state = client.getGameState();
        return state == GameState.LOGIN_SCREEN
            || state == GameState.LOGIN_SCREEN_AUTHENTICATOR
            || state == GameState.LOGGING_IN
            || state == GameState.HOPPING;
    }

    private void inspectLoginGroup(int groupId) {
        if (System.currentTimeMillis() > loginInspectionDeadline || inspectedLoginGroups.contains(groupId)) {
            return;
        }

        Map<Integer, String> texts = new LinkedHashMap<>();
        for (int i = 0; i < 200; i++) {
            Widget widget = client.getWidget(groupId, i);
            if (widget != null) {
                collectWidgetTexts(widget, texts);
            }
        }

        if (texts.isEmpty()) {
            return;
        }

        inspectedLoginGroups.add(groupId);
        log.debug("[LoginInspect] groupId={} textos={}", groupId, texts.size());
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event) {
        GameState state = event.getGameState();
        if (!config.enableWelcome() || !isLoginScreenState()) {
            return;
        }

        loginInspectionDeadline = System.currentTimeMillis() + LOGIN_INSPECTION_WINDOW_MS;
        inspectedLoginGroups.clear();
        loginInterfaceGroups.clear();
        log.info("[LoginInspect] state={}", state);
        inspectVisibleLoginGroups();
    }

    @Subscribe
    public void onGameTick(GameTick event) {
        if (!config.enableWelcome() || !isLoginScreenState()) {
            return;
        }

        if (loginInspectionDeadline == 0L || System.currentTimeMillis() > loginInspectionDeadline) {
            loginInspectionDeadline = System.currentTimeMillis() + LOGIN_INSPECTION_WINDOW_MS;
        }

        inspectVisibleLoginGroups();
    }

    private void inspectVisibleLoginGroups() {
        for (int groupId = 0; groupId <= LOGIN_GROUP_SCAN_LIMIT; groupId++) {
            if (inspectedLoginGroups.contains(groupId)) {
                continue;
            }

            boolean foundAnyWidget = false;
            for (int childId = 0; childId < LOGIN_CHILD_SCAN_LIMIT; childId++) {
                if (client.getWidget(groupId, childId) != null) {
                    foundAnyWidget = true;
                    break;
                }
            }

            if (!foundAnyWidget) {
                continue;
            }

            loginInterfaceGroups.add(groupId);
            inspectLoginGroup(groupId);
        }
    }

    private void collectWidgetTexts(Widget widget, Map<Integer, String> texts) {
        if (widget == null) {
            return;
        }

        String clean = normalizeLookupText(cleanText(widget.getText()));
        if (!clean.isEmpty() && containsLetters(clean)) {
            texts.putIfAbsent(widget.getId(), clean);
        }

        Widget[] children = widget.getChildren();
        if (children != null) {
            for (Widget child : children) {
                collectWidgetTexts(child, texts);
            }
        }

        Widget[] dynamicChildren = widget.getDynamicChildren();
        if (dynamicChildren != null) {
            for (Widget child : dynamicChildren) {
                collectWidgetTexts(child, texts);
            }
        }

        Widget[] nestedChildren = widget.getNestedChildren();
        if (nestedChildren != null) {
            for (Widget child : nestedChildren) {
                collectWidgetTexts(child, texts);
            }
        }
    }

    private String buildWidgetTextSnapshot(int interfaceId) {
        Widget root = client.getWidget(interfaceId, 0);
        if (root == null || root.isHidden()) {
            return "";
        }

        Map<Integer, String> texts = new LinkedHashMap<>();
        collectWidgetTexts(root, texts);
        if (texts.isEmpty()) {
            return "";
        }

        StringBuilder snapshot = new StringBuilder();
        for (Map.Entry<Integer, String> entry : texts.entrySet()) {
            snapshot.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
        return snapshot.toString();
    }

    private boolean containsLetters(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    @Subscribe(priority = 1000f)
    public void onMenuOptionClicked(MenuOptionClicked event) {
        examinePluginBridge.restoreEnglishOption(event, this);

        if (!skillGuideOpen || !config.enableSkillGuide()) {
            return;
        }

        String option = event.getMenuOption();
        log.info("[DEBUG MenuOptionClicked] option='{}' target='{}' action={}",
            option, event.getMenuTarget(), event.getMenuAction());
        if ("View".equals(option) || "Visualizar".equals(option)) {
            skillGuideNeedsTranslation = true;
            translateInterface(SKILL_GUIDE);
        }
    }

    @Subscribe
    public void onBeforeRender(BeforeRender event) {
        suppressMouseHighlightTooltipForTranslatedMenuOptions();
        translateDynamicInterfaces();

        if (!skillGuideOpen || !config.enableSkillGuide()) {
            return;
        }

        Widget root = client.getWidget(SKILL_GUIDE, 0);
        if (root == null || root.isHidden()) {
            skillGuideOpen = false;
            skillGuideNeedsTranslation = false;
            return;
        }

        if (skillGuideNeedsTranslation) {
            skillGuideNeedsTranslation = false;
            translateInterface(SKILL_GUIDE);
        }
    }

    private void translateDynamicInterfaces() {
        if (config.enableMenuEntries()) {
            String tutorialSnapshot = buildWidgetTextSnapshot(TUTORIAL_PLAYER_EXPERIENCE);
            String displayNameSnapshot = buildWidgetTextSnapshot(TUTORIAL_DISPLAY_NAME);
            String snapshot = !displayNameSnapshot.isEmpty() ? displayNameSnapshot : tutorialSnapshot;

            if (!snapshot.isEmpty() && !snapshot.equals(lastTutorialPlayerExperienceSnapshot)) {
                lastTutorialPlayerExperienceSnapshot = snapshot;
                if (!displayNameSnapshot.isEmpty()) {
                    translateInterface(TUTORIAL_DISPLAY_NAME);
                }
                if (!tutorialSnapshot.isEmpty()) {
                    translateInterface(TUTORIAL_PLAYER_EXPERIENCE);
                }
            }

            Widget macroMimeRoot = client.getWidget(MACRO_MIME_EMOTES, 0);
            if (macroMimeRoot != null && !macroMimeRoot.isHidden()) {
                translateInterface(MACRO_MIME_EMOTES);
            }

            Widget craftingGoldRoot = client.getWidget(CRAFTING_GOLD, 0);
            if (craftingGoldRoot != null && !craftingGoldRoot.isHidden()) {
                translateInterface(CRAFTING_GOLD);
            }
        }

        if (config.enableGameMessages()) {
            String overlaySnapshot = buildWidgetTextSnapshot(CHAT_OVERLAY);
            if (!overlaySnapshot.isEmpty() && !overlaySnapshot.equals(lastChatOverlaySnapshot)) {
                lastChatOverlaySnapshot = overlaySnapshot;
                translateInterface(CHAT_OVERLAY);
            }
        }

        if (config.enableWelcome()) {
            Widget welcomeRoot = client.getWidget(WELCOME_SCREEN, 0);
            if (welcomeRoot != null && !welcomeRoot.isHidden()) {
                translateInterface(WELCOME_SCREEN);
            }

            if (isLoginScreenState()) {
                for (int groupId : loginInterfaceGroups) {
                    if (groupId != WELCOME_SCREEN) {
                        translateInterface(groupId);
                    }
                }
            }
        }
    }

    private void suppressMouseHighlightTooltipForTranslatedMenuOptions() {
        if (!config.enableMenuEntries() || client.isMenuOpen()) {
            return;
        }

        MenuEntry[] menuEntries = client.getMenuEntries();
        if (menuEntries == null || menuEntries.length == 0) {
            return;
        }

        MenuEntry lastEntry = menuEntries[menuEntries.length - 1];
        if (lastEntry == null) {
            return;
        }

        String option = stripMenuText(lastEntry.getOption());
        if (!TRIVIAL_TRANSLATED_MENU_OPTIONS.contains(option)) {
            return;
        }

        int currentCycle = client.getGameCycle();
        int tooltipTimeout = client.getVarcIntValue(VarClientID.TOOLTIP_TIME);
        if (tooltipTimeout <= currentCycle) {
            client.setVarcIntValue(VarClientID.TOOLTIP_TIME, currentCycle + 1);
        }
    }

    private void translateInterface(int interfaceId) {
        if (interfaceId == ITEM_PREVIEW) {
            log.info("[ItemPreview] Traduzindo interface 203");
        }
        if (interfaceId == SKILL_GUIDE) {
            log.info("[SkillGuide] traducao iniciada");
        }

        for (int i = 0; i < 100; i++) {
            Widget widget = client.getWidget(interfaceId, i);
            if (widget != null) {
                translateWidget(widget, interfaceId);
            }
        }
    }

    private void translateWidget(Widget widget, int interfaceId) {
        if (widget == null) {
            return;
        }

        String text = widget.getText();
        if (text != null && !text.isEmpty()) {
            if (interfaceId == ITEM_PREVIEW) {
                log.info("[ItemPreview] processando texto: {}", text);
            }

            int wBefore = widget.getWidth();
            int hBefore = widget.getHeight();
            int xBefore = widget.getRelativeX();
            int yBefore = widget.getRelativeY();
            int idBefore = widget.getId();
            int parentId = widget.getParentId();
            int lineHeightAntes = widget.getLineHeight();
            int linesAntes = countLines(text);

            applyLineHeightFix(widget, interfaceId, lineHeightAntes);

            String translated = translateWidgetText(text, interfaceId);
            if (translated != null) {
                int canvasW = client.getCanvasWidth();
                int canvasH = client.getCanvasHeight();
                log.debug("[WidgetDebug] id={} parentId={} pos=({},{}) size=({},{}) canvas=({},{}) textLen={} transLen={}",
                    idBefore, parentId, xBefore, yBefore, wBefore, hBefore,
                    canvasW, canvasH, text.length(), translated.length());
                log.debug("[WidgetDebug] text='{}'", text.length() > 80 ? text.substring(0, 80) + "..." : text);
                log.debug("[WidgetDebug] trans='{}'", translated.length() > 80 ? translated.substring(0, 80) + "..." : translated);
                log.debug("[LineHeightDebug] ANTES: id={} lineHeight={} linhas={}", idBefore, lineHeightAntes, linesAntes);

                widget.setText(translated);

                int lineHeightDepois = widget.getLineHeight();
                int linesDepois = countLines(translated);
                log.debug("[LineHeightDebug] DEPOIS: id={} lineHeight={} linhas={}", idBefore, lineHeightDepois, linesDepois);
                if (lineHeightAntes != lineHeightDepois) {
                    log.debug("[LineHeightDebug] MUDOU! id={} {} -> {}", idBefore, lineHeightAntes, lineHeightDepois);
                }

                applyLineHeightFix(widget, interfaceId, Math.max(lineHeightAntes, lineHeightDepois));

                int wAfter = widget.getWidth();
                int hAfter = widget.getHeight();
                if (wAfter != wBefore || hAfter != hBefore) {
                    log.debug("[WidgetDebug] CHANGED! id={} {}x{} -> {}x{}", idBefore, wBefore, hBefore, wAfter, hAfter);
                }
                return;
            }
        }

        Widget[] children = widget.getChildren();
        if (children != null) {
            for (Widget child : children) {
                translateWidget(child, interfaceId);
            }
        }

        Widget[] dynamicChildren = widget.getDynamicChildren();
        if (dynamicChildren != null) {
            for (Widget child : dynamicChildren) {
                translateWidget(child, interfaceId);
            }
        }

        Widget[] nestedChildren = widget.getNestedChildren();
        if (nestedChildren != null) {
            for (Widget child : nestedChildren) {
                translateWidget(child, interfaceId);
            }
        }
    }

    private void applyLineHeightFix(Widget widget, int interfaceId, int referenceLineHeight) {
        if (!config.enableTextWrapFix() || widget == null || referenceLineHeight <= 18) {
            return;
        }

        // Chat/game chat widgets use their own spacing and get visually squashed if we force line height.
        if (interfaceId == CHATBOX_UNIVERSE || interfaceId == CHAT_OVERLAY) {
            return;
        }

        if (widget.getLineHeight() == 18) {
            return;
        }

        widget.setLineHeight(18);
        log.info("[LineHeightFix] id={} {} -> 18", widget.getId(), referenceLineHeight);
    }

    private int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    private String translateWidgetText(String originalText, int interfaceId) {
        String cleanText = normalizeLookupText(cleanText(originalText));
        if (cleanText.isEmpty()) {
            return null;
        }

        String numberingPrefix = QuestHelperCompat.extractNumberingPrefix(cleanText);
        String lookup = numberingPrefix.isEmpty() ? cleanText : QuestHelperCompat.stripNumberingPrefix(cleanText);

        String specialTranslation = welcomeTranslationService.translateSpecialText(lookup, interfaceId, loginInterfaceGroups);
        if (specialTranslation != null) {
            return preserveStartTags(originalText) + numberingPrefix + specialTranslation;
        }

        TranslationState state = translationState;
        TranslationDomain domain = domainForInterface(interfaceId, state);
        if (domain.values.contains(lookup)) {
            return null;
        }

        String translation = TranslationLookupHelper.findTranslation(domain.translations, domain.regexPatterns, lookup);

        if (translation != null && interfaceId == CHAT_OVERLAY) {
            translation = normalizeChatOverlayTags(translation);
        }

        return translation == null ? null : preserveStartTags(originalText) + numberingPrefix + translation;
    }

    private String normalizeChatOverlayTags(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }

        return BR_TAG.matcher(text)
            .replaceAll("\n")
            .replace("</col>", "<col=000000>");
    }

    private TranslationDomain domainForInterface(int interfaceId, TranslationState state) {
        if (interfaceId == SKILL_GUIDE) {
            return new TranslationDomain(state.translationsSkills, state.translationSkillsValues, Collections.emptyList());
        }
        if (interfaceId == QUEST_JOURNAL_MINIMAP || interfaceId == QUEST_JOURNAL) {
            return new TranslationDomain(state.translationsQuests, state.translationQuestsValues, Collections.emptyList());
        }
        if (interfaceId == ITEM_PREVIEW || interfaceId == BOOKS_NOTES) {
            return new TranslationDomain(state.translationsItems, state.translationItemsValues, Collections.emptyList());
        }
        if (interfaceId == PLAYER_DESIGN
            || interfaceId == TUTORIAL_PLAYER_EXPERIENCE
            || interfaceId == TUTORIAL_DISPLAY_NAME
            || interfaceId == MACRO_MIME_EMOTES
            || interfaceId == CRAFTING_GOLD) {
            return new TranslationDomain(state.translationsMenu, state.translationMenuValues, Collections.emptyList());
        }
        if (interfaceId == CHAT_OVERLAY) {
            return new TranslationDomain(
                state.translationsGameMessage,
                state.translationGameMessageValues,
                state.regexGameMessageTranslations
            );
        }
        if (interfaceId == WELCOME_SCREEN) {
            return new TranslationDomain(
                state.translationsWelcome,
                state.translationWelcomeValues,
                state.regexWelcomeTranslations
            );
        }
        if (loginInterfaceGroups.contains(interfaceId)) {
            return new TranslationDomain(
                state.translationsWelcome,
                state.translationWelcomeValues,
                state.regexWelcomeTranslations
            );
        }
        if (interfaceId == SETTINGS) {
            return new TranslationDomain(state.translationsSettings, state.translationSettingsValues, Collections.emptyList());
        }
        return new TranslationDomain(state.translations, state.translationValues, state.regexTranslations);
    }

    @Subscribe
    public void onOverheadTextChanged(OverheadTextChanged event) {
        if (!config.enableOverhead()) {
            return;
        }

        Actor actor = event.getActor();
        if (!(actor instanceof NPC)) {
            return;
        }

        String clean = cleanText(event.getOverheadText());
        if (clean.length() <= 3) {
            return;
        }

        String translation = translationState.translationsOverhead.get(clean);
        if (translation != null) {
            actor.setOverheadText(translation);
        }
    }

    @Subscribe
    public void onPostMenuSort(PostMenuSort event) {
        if (!config.enableMenuEntries()) {
            return;
        }

        translateMenu(client.getMenu());
    }

    private void translateMenu(Menu menu) {
        if (menu == null) {
            return;
        }

        for (MenuEntry entry : menu.getMenuEntries()) {
            translateMenuEntry(entry);

            Menu subMenu = entry.getSubMenu();
            if (subMenu != null) {
                translateMenu(subMenu);
            }
        }
    }

    private void translateMenuEntry(MenuEntry entry) {
        if (entry == null) {
            return;
        }

        String option = entry.getOption();
        if (option == null || option.isEmpty()) {
            return;
        }

        String cleanOption = HTML_TAG.matcher(option).replaceAll("").trim();
        String translation = translationState.translationsMenu.get(cleanOption);
        if (translation != null && !translation.equals(cleanOption)) {
            entry.setOption(option.replaceAll(Pattern.quote(cleanOption), Matcher.quoteReplacement(translation)));
        }
    }

    boolean isMenuTranslationEnabled() {
        return config.enableMenuEntries();
    }

    String reverseTranslateMenuOption(String option) {
        if (option == null || option.isEmpty()) {
            return null;
        }

        String normalized = normalizeMenuLookup(option);
        if (normalized.isEmpty()) {
            return null;
        }

        String english = translationState.reverseTranslationsMenu.get(normalized);
        if (english == null || english.equals(normalized)) {
            return null;
        }

        return english;
    }

    private String stripMenuText(String text) {
        return HTML_TAG.matcher(text).replaceAll("").trim();
    }

    private String normalizeMenuLookup(String text) {
        return stripMenuText(text).toLowerCase(Locale.ROOT);
    }

    @Subscribe
    public void onChatMessage(ChatMessage event) {
        if (!config.enableGameMessages()) {
            return;
        }

        if (!shouldTranslateChatMessage(event.getType())) {
            return;
        }

        String clean = cleanText(event.getMessage());
        TranslationState state = translationState;
        if (clean.isEmpty() || state.translationGameMessageValues.contains(clean)) {
            return;
        }

        String translation = TranslationLookupHelper.findTranslation(
            state.translationsGameMessage,
            state.regexGameMessageTranslations,
            clean
        );
        if (translation == null) {
            return;
        }

        if (shouldDeferRichChatOverlayTranslation(translation)) {
            translateInterface(CHAT_OVERLAY);
            return;
        }

        translation = normalizeChatOverlayTags(translation);

        log.debug("[ChatTranslate] type={} translatedLen={}", event.getType(), translation.length());

        MessageNode messageNode = event.getMessageNode();
        if (messageNode != null) {
            messageNode.setValue(translation);
            messageNode.setRuneLiteFormatMessage(translation);
        }
        event.setMessage(translation);
    }

    private boolean shouldDeferRichChatOverlayTranslation(String translation) {
        if (translation == null) {
            return false;
        }

        if (!containsRichOverlayFormatting(translation)) {
            return false;
        }

        return !buildWidgetTextSnapshot(CHAT_OVERLAY).isEmpty();
    }

    private boolean containsRichOverlayFormatting(String text) {
        return text.contains("<br") || text.contains("</col>") || text.contains("\n");
    }

    private boolean shouldTranslateChatMessage(ChatMessageType type) {
        if (type == null) {
            return false;
        }

        switch (type) {
            case GAMEMESSAGE:
            case LEVELUPMESSAGE:
            case ENGINE:
            case SPAM:
            case MESBOX:
            case CONSOLE:
            case DIDYOUKNOW:
            case LOGINLOGOUTNOTIFICATION:
            case ITEM_EXAMINE:
            case NPC_EXAMINE:
            case OBJECT_EXAMINE:
                return true;
            case WELCOME:
                return config.enableWelcome();
            default:
                return false;
        }
    }

    private String cleanText(String text) {
        if (text == null) {
            return "";
        }

        String clean = BR_TAG.matcher(text).replaceAll(" ");
        clean = HTML_TAG.matcher(clean).replaceAll(" ");
        return clean.replaceAll("\\s+", " ").trim();
    }

    private String normalizeLookupText(String text) {
        return text
            .replaceAll("\\s+([.,!?])", "$1")
            .replaceAll("([Hh])ardcore Ironmen ", "$1ardcore Ironman ")
            .replaceAll("standard Ironmen ", "standard Ironman ");
    }

    private String preserveStartTags(String text) {
        Matcher matcher = START_TAGS.matcher(text);
        return matcher.find() ? matcher.group() : "";
    }

    private static final class TranslationDomain {
        private final Map<String, String> translations;
        private final Set<String> values;
        private final List<TranslationLookupHelper.PatternEntry> regexPatterns;

        private TranslationDomain(
            Map<String, String> translations,
            Set<String> values,
            List<TranslationLookupHelper.PatternEntry> regexPatterns
        ) {
            this.translations = translations;
            this.values = values;
            this.regexPatterns = regexPatterns;
        }
    }

    private static final class TranslationState {
        private final Map<String, String> translations;
        private final Map<String, String> translationsSkills;
        private final Map<String, String> translationsQuests;
        private final Map<String, String> translationsItems;
        private final Map<String, String> translationsMenu;
        private final Map<String, String> translationsOverhead;
        private final Map<String, String> translationsGameMessage;
        private final Map<String, String> translationsWelcome;
        private final Map<String, String> translationsSettings;
        private final Set<String> translationValues;
        private final Set<String> translationSkillsValues;
        private final Set<String> translationQuestsValues;
        private final Set<String> translationItemsValues;
        private final Set<String> translationMenuValues;
        private final Set<String> translationGameMessageValues;
        private final Set<String> translationWelcomeValues;
        private final Set<String> translationSettingsValues;
        private final List<TranslationLookupHelper.PatternEntry> regexTranslations;
        private final List<TranslationLookupHelper.PatternEntry> regexGameMessageTranslations;
        private final List<TranslationLookupHelper.PatternEntry> regexWelcomeTranslations;
        private final Map<String, String> reverseTranslationsMenu;

        private TranslationState(
            Map<String, String> translations,
            Map<String, String> translationsSkills,
            Map<String, String> translationsQuests,
            Map<String, String> translationsItems,
            Map<String, String> translationsMenu,
            Map<String, String> translationsOverhead,
            Map<String, String> translationsGameMessage,
            Map<String, String> translationsWelcome,
            Map<String, String> translationsSettings,
            Set<String> translationValues,
            Set<String> translationSkillsValues,
            Set<String> translationQuestsValues,
            Set<String> translationItemsValues,
            Set<String> translationMenuValues,
            Set<String> translationGameMessageValues,
            Set<String> translationWelcomeValues,
            Set<String> translationSettingsValues,
            List<TranslationLookupHelper.PatternEntry> regexTranslations,
            List<TranslationLookupHelper.PatternEntry> regexGameMessageTranslations,
            List<TranslationLookupHelper.PatternEntry> regexWelcomeTranslations,
            Map<String, String> reverseTranslationsMenu
        ) {
            this.translations = translations;
            this.translationsSkills = translationsSkills;
            this.translationsQuests = translationsQuests;
            this.translationsItems = translationsItems;
            this.translationsMenu = translationsMenu;
            this.translationsOverhead = translationsOverhead;
            this.translationsGameMessage = translationsGameMessage;
            this.translationsWelcome = translationsWelcome;
            this.translationsSettings = translationsSettings;
            this.translationValues = translationValues;
            this.translationSkillsValues = translationSkillsValues;
            this.translationQuestsValues = translationQuestsValues;
            this.translationItemsValues = translationItemsValues;
            this.translationMenuValues = translationMenuValues;
            this.translationGameMessageValues = translationGameMessageValues;
            this.translationWelcomeValues = translationWelcomeValues;
            this.translationSettingsValues = translationSettingsValues;
            this.regexTranslations = regexTranslations;
            this.regexGameMessageTranslations = regexGameMessageTranslations;
            this.regexWelcomeTranslations = regexWelcomeTranslations;
            this.reverseTranslationsMenu = reverseTranslationsMenu;
        }

        private static TranslationState empty() {
            return new TranslationState(
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyMap()
            );
        }
    }

    private static final class TranslationRepository {
        private static final String TRANSLATIONS = "/com/osrstranslate/translations.json";
        private static final String TRANSLATIONS_SKILLS = "/com/osrstranslate/translations_skills.json";
        private static final String TRANSLATIONS_QUESTS = "/com/osrstranslate/translations_quests.json";
        private static final String TRANSLATIONS_ITEMS = "/com/osrstranslate/translations_items.json";
        private static final String TRANSLATIONS_MENU = "/com/osrstranslate/translations_menu.json";
        private static final String TRANSLATIONS_OVERHEAD = "/com/osrstranslate/translations_overhead.json";
        private static final String TRANSLATIONS_GAME_MESSAGE = "/com/osrstranslate/translations_game_message.json";
        private static final String TRANSLATIONS_WELCOME = "/com/osrstranslate/translations_welcome.json";
        private static final String TRANSLATIONS_SETTINGS = "/com/osrstranslate/translations_settings.json";

        private final Map<String, File> hotReloadFiles = new LinkedHashMap<>();
        private final Map<String, AtomicLong> lastModified = new LinkedHashMap<>();

        private TranslationRepository() {
            lastModified.put(TRANSLATIONS, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_SKILLS, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_QUESTS, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_ITEMS, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_MENU, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_OVERHEAD, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_GAME_MESSAGE, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_WELCOME, new AtomicLong(0));
            lastModified.put(TRANSLATIONS_SETTINGS, new AtomicLong(0));
        }

        private void configureHotReloadFiles(Class<?> owner) {
            hotReloadFiles.put(TRANSLATIONS, resolveHotReloadFile(owner, TRANSLATIONS));
            hotReloadFiles.put(TRANSLATIONS_SKILLS, resolveHotReloadFile(owner, TRANSLATIONS_SKILLS));
            hotReloadFiles.put(TRANSLATIONS_QUESTS, resolveHotReloadFile(owner, TRANSLATIONS_QUESTS));
            hotReloadFiles.put(TRANSLATIONS_ITEMS, resolveHotReloadFile(owner, TRANSLATIONS_ITEMS));
            hotReloadFiles.put(TRANSLATIONS_MENU, resolveHotReloadFile(owner, TRANSLATIONS_MENU));
            hotReloadFiles.put(TRANSLATIONS_OVERHEAD, resolveHotReloadFile(owner, TRANSLATIONS_OVERHEAD));
            hotReloadFiles.put(TRANSLATIONS_GAME_MESSAGE, resolveHotReloadFile(owner, TRANSLATIONS_GAME_MESSAGE));
            hotReloadFiles.put(TRANSLATIONS_WELCOME, resolveHotReloadFile(owner, TRANSLATIONS_WELCOME));
            hotReloadFiles.put(TRANSLATIONS_SETTINGS, resolveHotReloadFile(owner, TRANSLATIONS_SETTINGS));
        }

        private TranslationState loadState(Class<?> owner) {
            Map<String, String> translations = loadMap(owner, TRANSLATIONS);
            Map<String, String> translationsSkills = loadMap(owner, TRANSLATIONS_SKILLS);
            Map<String, String> translationsQuests = loadMap(owner, TRANSLATIONS_QUESTS);
            Map<String, String> translationsItems = loadMap(owner, TRANSLATIONS_ITEMS);
            Map<String, String> translationsMenu = loadMap(owner, TRANSLATIONS_MENU);
            Map<String, String> translationsOverhead = loadMap(owner, TRANSLATIONS_OVERHEAD);
            Map<String, String> translationsGameMessage = loadMap(owner, TRANSLATIONS_GAME_MESSAGE);
            Map<String, String> translationsWelcome = loadMap(owner, TRANSLATIONS_WELCOME);
            Map<String, String> translationsSettings = loadMap(owner, TRANSLATIONS_SETTINGS);

            TranslationState state = new TranslationState(
                translations,
                translationsSkills,
                translationsQuests,
                translationsItems,
                translationsMenu,
                translationsOverhead,
                translationsGameMessage,
                translationsWelcome,
                translationsSettings,
                new HashSet<>(translations.values()),
                new HashSet<>(translationsSkills.values()),
                new HashSet<>(translationsQuests.values()),
                new HashSet<>(translationsItems.values()),
                new HashSet<>(translationsMenu.values()),
                new HashSet<>(translationsGameMessage.values()),
                new HashSet<>(translationsWelcome.values()),
                new HashSet<>(translationsSettings.values()),
                TranslationLookupHelper.compileRegexTranslations(translations),
                TranslationLookupHelper.compileRegexTranslations(translationsGameMessage),
                TranslationLookupHelper.compileRegexTranslations(translationsWelcome),
                buildReverseMenuMap(translationsMenu)
            );

            log.info(
                "PT-BR carregado: dialogos={} skills={} quests={} items={} menu={} overhead={} gameMessages={} welcome={} settings={} regex={} welcomeRegex={}",
                translations.size(),
                translationsSkills.size(),
                translationsQuests.size(),
                translationsItems.size(),
                translationsMenu.size(),
                translationsOverhead.size(),
                translationsGameMessage.size(),
                translationsWelcome.size(),
                translationsSettings.size(),
                state.regexTranslations.size(),
                state.regexWelcomeTranslations.size()
            );
            return state;
        }

        private TranslationState reloadIfChanged(Class<?> owner) {
            boolean changed = false;
            for (Map.Entry<String, File> entry : hotReloadFiles.entrySet()) {
                changed |= checkHotReloadFile(entry.getKey(), entry.getValue());
            }
            return changed ? loadState(owner) : null;
        }

        private boolean checkHotReloadFile(String resourcePath, File file) {
            if (file == null || !file.exists()) {
                return false;
            }

            long current = file.lastModified();
            AtomicLong lastModifiedRef = lastModified.get(resourcePath);
            long previous = lastModifiedRef.get();
            if (current > previous) {
                lastModifiedRef.set(current);
                return previous != 0;
            }
            return false;
        }

        private Map<String, String> loadMap(Class<?> owner, String path) {
            try (InputStream is = openTranslationStream(owner, path)) {
                if (is == null) {
                    log.warn("Arquivo de traducao nao encontrado: {}", path);
                    return Collections.emptyMap();
                }
                return TranslationLookupHelper.parseJsonMap(is);
            } catch (Exception e) {
                log.error("Erro ao carregar {}", path, e);
                return Collections.emptyMap();
            }
        }

        private InputStream openTranslationStream(Class<?> owner, String path) throws Exception {
            File hotReloadTarget = hotReloadFiles.get(path);
            if (hotReloadTarget != null && hotReloadTarget.exists()) {
                AtomicLong lastModifiedRef = lastModified.get(path);
                if (lastModifiedRef != null) {
                    lastModifiedRef.set(hotReloadTarget.lastModified());
                }
                return new FileInputStream(hotReloadTarget);
            }
            return owner.getResourceAsStream(path);
        }

        private File resolveHotReloadFile(Class<?> owner, String resourcePath) {
            try {
                java.net.URL url = owner.getResource(resourcePath);
                if (url == null || !"file".equals(url.getProtocol())) {
                    return null;
                }

                File buildFile = new File(url.toURI());
                File srcFile = new File(buildFile.getAbsolutePath()
                    .replace(
                        File.separator + "build" + File.separator + "resources" + File.separator + "main" + File.separator,
                        File.separator + "src" + File.separator + "main" + File.separator + "resources" + File.separator
                    ));

                File resolved = srcFile.exists() ? srcFile : buildFile;
                log.info("Hot-reload ativo: monitorando {}", resolved.getAbsolutePath());
                return resolved;
            } catch (Exception e) {
                log.debug("Nao foi possivel resolver hot-reload para {}", resourcePath, e);
                return null;
            }
        }

        private Map<String, String> buildReverseMenuMap(Map<String, String> source) {
            Map<String, String> reverse = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : source.entrySet()) {
                String key = stripMenuText(entry.getKey());
                String value = normalizeMenuLookup(entry.getValue());
                if (key.isEmpty() || value.isEmpty()) {
                    continue;
                }
                reverse.putIfAbsent(value, key);
            }
            return reverse;
        }

        private String stripMenuText(String text) {
            return text.replaceAll("<[^>]+>", "").trim();
        }

        private String normalizeMenuLookup(String text) {
            return stripMenuText(text).toLowerCase(Locale.ROOT);
        }
    }

    private static final class WelcomeTranslationService {
        private static final int WELCOME_SCREEN = 378;
        private static final Pattern WELCOME_LAST_LOGIN_PATTERN =
            Pattern.compile("^You last logged in (.+) ago\\.$");
        private static final Pattern ENGLISH_DURATION_UNIT_PATTERN =
            Pattern.compile("\\b(\\d[\\d,]*)\\s+(day|days|hour|hours|minute|minutes|second|seconds)\\b");
        private static final Pattern ENGLISH_SINGLE_DURATION_UNIT_PATTERN =
            Pattern.compile("\\b(a|an)\\s+(day|hour|minute|second)\\b");
        private static final Pattern HANS_PATTERN = Pattern.compile(
            "^You've spent (\\d[\\d,]*) day(?:s)?, (\\d[\\d,]*) hour(?:s)?, "
                + "(\\d[\\d,]*) minute(?:s)? in the world since you arrived "
                + "(\\d[\\d,]*) day(?:s)? ago\\.$"
        );
        private static final Pattern NUMBER_PATTERN = Pattern.compile("(\\d[\\d,]*)");

        private String translateSpecialText(String lookup, int interfaceId, Set<Integer> loginInterfaceGroups) {
            if (isHansTimePlayedMessage(lookup)) {
                return translateHans(lookup);
            }

            if (interfaceId != WELCOME_SCREEN && !loginInterfaceGroups.contains(interfaceId)) {
                return null;
            }

            Matcher matcher = WELCOME_LAST_LOGIN_PATTERN.matcher(lookup);
            if (!matcher.matches()) {
                return null;
            }

            return "Sua última sessão foi há " + translateEnglishDuration(matcher.group(1)) + ".";
        }

        private boolean isHansTimePlayedMessage(String lookup) {
            return lookup.startsWith("You've spent")
                && lookup.contains("in the world since you arrived")
                && lookup.endsWith("ago.");
        }

        private String translateHans(String clean) {
            Matcher matcher = HANS_PATTERN.matcher(clean);
            if (matcher.matches()) {
                return "Voce passou " + matcher.group(1) + " dias, "
                    + matcher.group(2) + " horas, " + matcher.group(3)
                    + " minutos no mundo desde que chegou "
                    + matcher.group(4) + " dias atras.";
            }

            Matcher fallback = NUMBER_PATTERN.matcher(clean);
            String daysInWorld = findNext(fallback);
            String hoursInWorld = findNext(fallback);
            String minutesInWorld = findNext(fallback);
            String daysSinceArrival = findNext(fallback);

            return "Voce passou " + daysInWorld + " dias, "
                + hoursInWorld + " horas, " + minutesInWorld
                + " minutos no mundo desde que chegou "
                + daysSinceArrival + " dias atras.";
        }

        private String findNext(Matcher matcher) {
            return matcher.find() ? matcher.group(1) : "";
        }

        private String translateEnglishDuration(String text) {
            Matcher matcher = ENGLISH_DURATION_UNIT_PATTERN.matcher(text);
            StringBuffer translated = new StringBuffer();
            boolean found = false;

            while (matcher.find()) {
                found = true;
                String amount = matcher.group(1);
                String unit = matcher.group(2);
                matcher.appendReplacement(
                    translated,
                    Matcher.quoteReplacement(amount + " " + translateDurationUnit(unit))
                );
            }

            if (!found) {
                Matcher singleMatcher = ENGLISH_SINGLE_DURATION_UNIT_PATTERN.matcher(text);
                StringBuffer singleTranslated = new StringBuffer();
                boolean singleFound = false;

                while (singleMatcher.find()) {
                    singleFound = true;
                    String unit = singleMatcher.group(2);
                    singleMatcher.appendReplacement(
                        singleTranslated,
                        Matcher.quoteReplacement("1 " + translateDurationUnit(unit))
                    );
                }

                if (!singleFound) {
                    return text;
                }

                singleMatcher.appendTail(singleTranslated);
                return singleTranslated.toString();
            }

            matcher.appendTail(translated);
            return translated.toString();
        }

        private String translateDurationUnit(String unit) {
            switch (unit) {
                case "day":
                    return "dia";
                case "days":
                    return "dias";
                case "hour":
                    return "hora";
                case "hours":
                    return "horas";
                case "minute":
                    return "minuto";
                case "minutes":
                    return "minutos";
                case "second":
                    return "segundo";
                case "seconds":
                    return "segundos";
                default:
                    return unit;
            }
        }
    }

    @Provides
    OsrsTranslateConfig provideConfig(ConfigManager configManager) {
        return configManager.getConfig(OsrsTranslateConfig.class);
    }

    /**
     * Faz quebra de linha justificada: distribui palavras pra cada linha ter tamanho similar.
     * @param text texto a quebrar
     * @param maxCharsPorLinha número máximo de caracteres por linha
     * @return texto com quebras de linha (\n) balanceadas
     */
    }
