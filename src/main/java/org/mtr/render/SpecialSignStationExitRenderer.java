package org.mtr.render;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.resources.ResourceLocation;
import org.jspecify.annotations.Nullable;
import org.mtr.core.data.StationExit;

import java.util.List;
import org.mtr.font.FontRenderHelper;
import org.mtr.font.FontRenderOptions;
import org.mtr.tool.DataHelper;
import org.mtr.tool.GuiHelper;

public final class SpecialSignStationExitRenderer extends SpecialSignRouteStationExitRendererBase<StationExit> {

	private static final String[] DEFAULT_EXIT_NAMES = {"A", "B", "C", "D"};

	@Override
	protected boolean calculateTextWidths() {
		return false;
	}

	@Override
	protected void renderOverlayText(PoseStack matrixStack, String overlayText, ResourceLocation font, float x, float y, float zOffset, float width, float height, float padding, boolean flipText) {
		final float innerWidth = width - padding * 2;
		if (innerWidth <= 0) {
			// No horizontal room left for the identifier: drawing with a zero/negative
			// width makes FontRenderHelper treat the space as unlimited and the letter
			// lands outside the tile instead of being scaled to fit.
			return;
		}
		renderText(matrixStack, overlayText, font, x, y, zOffset * 2, innerWidth, height);
	}

	@Override
	protected int getColor(@Nullable StationExit data) {
		return GuiHelper.WHITE_COLOR;
	}

	/**
	 * The destination text drawn beside a single selected exit. The aggregated entry of an
	 * identifier ("A") carries the destinations of every exit sharing it, and this used to be
	 * their plain first element in station order: a sub-exit entered as English-only ("A1":
	 * "Lobby") ahead of the bilingual main exit ("A": "大堂|Lobby") made the "A" tile read
	 * English only — the Chinese was there and never drawn. The first destination that
	 * carries more than one language wins; otherwise the first one, as before.
	 */
	@Nullable
	@Override
	protected String getText(@Nullable StationExit data, String customText) {
		if (data == null) {
			return customText;
		}
		final List<String> destinations = data.getDestinations();
		String first = destinations.isEmpty() ? null : destinations.get(0);
		for (int i = 0; i < destinations.size(); i++) {
			if (destinations.get(i).contains("|")) {
				return destinations.get(i);
			}
		}
		return first;
	}

	@Override
	protected String getOverlayText(@Nullable StationExit data, String customText) {
		return data == null ? DEFAULT_EXIT_NAMES[(int) (System.currentTimeMillis() / 2000) % DEFAULT_EXIT_NAMES.length] : data.getName();
	}

	public static void renderText(PoseStack matrixStack, String stationExitName, ResourceLocation font, float x, float y, float zOffset, float width, float height) {
		if (width <= 0 || height <= 0) {
			return;
		}
		final String[] stationExitNameSplit = DataHelper.getSplitStationExitName(stationExitName);
		final float textSize = height * GuiHelper.MINECRAFT_FONT_SIZE / GuiHelper.MINECRAFT_TEXT_LINE_HEIGHT;
		// Measured with the sign's own font: the widths place the sub-number after the identifier,
		// and the default (Noto) font is wider than the vanilla one the measurements used to
		// assume, so "A1" and wider identifiers had their number drawn into the identifier.
		final float width1 = FontRenderHelper.render(null, stationExitNameSplit[0], FontRenderOptions.builder().font(font).maxFontSize(textSize).build()).leftFloat();
		final float width2 = FontRenderHelper.render(null, stationExitNameSplit[1], FontRenderOptions.builder().font(font).maxFontSize(textSize / 2).build()).leftFloat();
		final float scale = Math.min(1, width / (width1 + width2));
		// x is the horizontal centre of the tile's inner text area (the caller passes
		// textureStart + tileWidth / 2) and y is its vertical centre. Centre the identifier
		// plus sub-number pair on x: the total drawn width is (width1 + width2) * scale.
		final float textX = x - (width1 + width2) * scale / 2;
		final float textY = y;

		FontRenderHelper.render(matrixStack, stationExitNameSplit[0], FontRenderOptions.builder()
			.font(font)
			.horizontalPositioning(FontRenderOptions.Alignment.START)
			.verticalPositioning(FontRenderOptions.Alignment.END)
			.horizontalSpace(width1 * scale)
			.verticalSpace(height)
			.horizontalTextAlignment(FontRenderOptions.Alignment.CENTER)
			.verticalTextAlignment(FontRenderOptions.Alignment.CENTER)
			.maxFontSize(textSize)
			.offsetX(textX)
			.offsetY(textY)
			.offsetZ(-zOffset)
			.textOverflow(FontRenderOptions.TextOverflow.COMPRESS)
			.build()
		);

		FontRenderHelper.render(matrixStack, stationExitNameSplit[1], FontRenderOptions.builder()
			.font(font)
			.horizontalPositioning(FontRenderOptions.Alignment.START)
			.verticalPositioning(FontRenderOptions.Alignment.END)
			.horizontalSpace(width2 * scale)
			.verticalSpace(height - textSize * 0.3125F)
			.horizontalTextAlignment(FontRenderOptions.Alignment.CENTER)
			.verticalTextAlignment(FontRenderOptions.Alignment.CENTER)
			.maxFontSize(textSize / 2)
			.offsetX(textX + width1 * scale)
			.offsetY(textY)
			.offsetZ(-zOffset)
			.textOverflow(FontRenderOptions.TextOverflow.COMPRESS)
			.build()
		);
	}
}
