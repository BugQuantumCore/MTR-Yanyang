package org.mtr.screen;

import gg.essential.elementa.constraints.PixelConstraint;
import gg.essential.elementa.constraints.RelativeConstraint;
import gg.essential.elementa.constraints.SiblingConstraint;
import net.minecraft.Util;
import net.minecraft.client.gui.screens.Screen;
import org.jspecify.annotations.Nullable;
import org.mtr.client.DynamicTextureCache;
import org.mtr.config.Client;
import org.mtr.config.Config;
import org.mtr.generated.lang.TranslationProvider;
import org.mtr.tool.GuiHelper;
import org.mtr.widget.ButtonComponent;
import org.mtr.widget.CheckboxComponent;
import org.mtr.widget.NumberInputComponent;

/**
 * Elementa configuration screen for client-side toggles and numeric options.
 */
public final class ConfigScreen extends SingleTabBackgroundScreenBase {

        private final Client client = Config.getClient();
        private final NumberInputComponent dynamicTextureResolutionInputComponent;
        private final NumberInputComponent trainOscillationInputComponent;
        private final NumberInputComponent railBakeCellSizeInputComponent;
        private final NumberInputComponent railBakeBudgetInputComponent;
        private final NumberInputComponent railBakeMaxVerticesInputComponent;

        private static final int LEFT_WIDTH = 96;

        public ConfigScreen(@Nullable Screen previousScreenLegacy) {
                super(previousScreenLegacy, TranslationProvider.GUI_MTR_MTR_OPTIONS.getString());

                createCheckbox(TranslationProvider.OPTIONS_MTR_SHOW_ANNOUNCEMENT_MESSAGES.getString(), client.getChatAnnouncements(), client::toggleChatAnnouncements);
                createCheckbox(TranslationProvider.OPTIONS_MTR_USE_TTS_ANNOUNCEMENTS.getString(), client.getTextToSpeechAnnouncements(), client::toggleTextToSpeechAnnouncements);
                createCheckbox(TranslationProvider.OPTIONS_MTR_HIDE_TRANSLUCENT_PARTS.getString(), client.getHideTranslucentParts(), client::toggleHideTranslucentParts);
                createLanguageOptions();

                dynamicTextureResolutionInputComponent = createNumberInput(TranslationProvider.OPTIONS_MTR_DYNAMIC_TEXTURE_RESOLUTION.getString(), Client.DYNAMIC_RESOLUTION_COUNT - 1, client.getDynamicTextureResolution());
                trainOscillationInputComponent = createNumberInput(TranslationProvider.OPTIONS_MTR_VEHICLE_OSCILLATION_MULTIPLIER.getString(), Client.TRAIN_OSCILLATION_COUNT, Math.round(client.getVehicleOscillationMultiplier() * 100));
                trainOscillationInputComponent.setSuffix("%");

                createCheckbox(TranslationProvider.OPTIONS_MTR_DEFAULT_RAIL_3D.getString(), client.getDefaultRail3D(), client::toggleDefaultRail3D);
                createCheckbox(TranslationProvider.OPTIONS_MTR_USE_MTR_FONT.getString(), client.getUseMTRFont(), client::toggleUseMTRFont);
                createCheckbox(TranslationProvider.OPTIONS_MTR_DISABLE_SHADOWS_FOR_SHADERS.getString(), client.getDisableShadowsForShaders(), client::toggleDisableShadowsForShaders);

                railBakeCellSizeInputComponent = createNumberInput(TranslationProvider.OPTIONS_MTR_RAIL_BAKE_CELL_SIZE.getString(), Client.RAIL_BAKE_CELL_SIZE_MAX, client.getRailBakeCellSize());
                railBakeBudgetInputComponent = createNumberInput(TranslationProvider.OPTIONS_MTR_RAIL_BAKE_BUDGET.getString(), Client.RAIL_BAKE_BUDGET_MAX_NANOS / 1_000_000, client.getRailBakeBudgetNanos() / 1_000_000);
                railBakeMaxVerticesInputComponent = createNumberInput(TranslationProvider.OPTIONS_MTR_RAIL_BAKE_MAX_VERTICES.getString(), Client.RAIL_BAKE_MAX_VERTICES_MAX / 1_000_000, client.getRailBakeMaxVertices() / 1_000_000);

                createNativeCommMethodOptions();

                final ButtonComponent supportButton = (ButtonComponent) new ButtonComponent(true)
                        .setChildOf(contentContainer)
                        .setY(new SiblingConstraint())
                        .setWidth(new RelativeConstraint());

                supportButton.setText(TranslationProvider.OPTIONS_MTR_SUPPORT_PATREON.getString());
                supportButton.onClick(() -> Util.getPlatform().openUri("https://www.patreon.com/minecraft_transit_railway"));
        }

        @Override
        public void onScreenClose() {
                client.setDynamicTextureResolution((int) dynamicTextureResolutionInputComponent.getValue());
                client.setVehicleOscillationMultiplier(trainOscillationInputComponent.getValue() / 100);
                client.setRailBakeCellSize((int) railBakeCellSizeInputComponent.getValue());
                client.setRailBakeBudgetNanos((long) railBakeBudgetInputComponent.getValue() * 1_000_000);
                client.setRailBakeMaxVertices((int) railBakeMaxVerticesInputComponent.getValue() * 1_000_000);
                DynamicTextureCache.instance.refresh();
                Config.save();
                super.onScreenClose();
        }

        private void createCheckbox(String label, boolean initialState, Runnable toggleAction) {
                final CheckboxComponent checkboxComponent = (CheckboxComponent) new CheckboxComponent()
                        .setChildOf(contentContainer)
                        .setY(new SiblingConstraint())
                        .setWidth(new RelativeConstraint());

                checkboxComponent.setText(label);
                checkboxComponent.onClick(toggleAction);
                checkboxComponent.setChecked(initialState);

                GuiHelper.createSpacing(contentContainer);
        }

        private void createLanguageOptions() {
                GuiHelper.createLabel(contentContainer, TranslationProvider.OPTIONS_MTR_LANGUAGE_OPTIONS.getString());

                final ButtonComponent languageButton = (ButtonComponent) new ButtonComponent(true)
                        .setChildOf(contentContainer)
                        .setY(new SiblingConstraint())
                        .setWidth(new PixelConstraint(LEFT_WIDTH));

                languageButton.setText(client.getLanguageDisplay().translationKey.getString());
                languageButton.onClick(() -> {
                        client.cycleLanguageDisplay();
                        languageButton.setText(client.getLanguageDisplay().translationKey.getString());
                });

                GuiHelper.createSpacing(contentContainer);
        }

        /**
         * "Java 与 C++ 通信方式" — the transport selector for the native Vulkan
         * OBJ pipeline. The current value's description renders below the
         * cycling button, so both halves of the setting are visible without a
         * tooltip; changing it takes effect the next time the native pipeline
         * initialises (a resource reload re-detects Vulkan).
         */
        private void createNativeCommMethodOptions() {
                GuiHelper.createLabel(contentContainer, TranslationProvider.OPTIONS_MTR_JAVA_CPP_COMMUNICATION_METHOD.getString());

                final ButtonComponent methodButton = (ButtonComponent) new ButtonComponent(true)
                        .setChildOf(contentContainer)
                        .setY(new SiblingConstraint())
                        .setWidth(new PixelConstraint(LEFT_WIDTH));

                methodButton.setText(client.getNativeCommMethod().translationKey.getString());
                methodButton.onClick(() -> {
                        client.cycleNativeCommMethod();
                        methodButton.setText(client.getNativeCommMethod().translationKey.getString());
                        Config.save();
                        org.mtr.MTR.LOGGER.info("[wrvk] Java-C++ communication method set to {}; it takes effect the next time the client starts", client.getNativeCommMethod());
                });

                GuiHelper.createLabel(contentContainer, client.getNativeCommMethod().descriptionKey.getString());
                GuiHelper.createSpacing(contentContainer);
        }

        private NumberInputComponent createNumberInput(String label, double max, double initialValue) {
                GuiHelper.createLabel(contentContainer, label);

                final NumberInputComponent numberInputComponent = (NumberInputComponent) new NumberInputComponent(0, max, 1, false, null)
                        .setChildOf(contentContainer)
                        .setY(new SiblingConstraint())
                        .setWidth(new PixelConstraint(LEFT_WIDTH));

                GuiHelper.createSpacing(contentContainer);
                numberInputComponent.setValue(initialValue);
                return numberInputComponent;
        }
}
