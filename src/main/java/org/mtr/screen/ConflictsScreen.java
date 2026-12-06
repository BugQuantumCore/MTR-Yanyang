package org.mtr.screen;

import gg.essential.elementa.components.UIWrappedText;
import gg.essential.elementa.constraints.*;
import org.mtr.data.SimulationConflicts;
import org.mtr.generated.lang.TranslationProvider;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import org.mtr.tool.GuiHelper;
import org.mtr.widget.BackgroundComponent;
import org.mtr.widget.ListComponent;
import org.mtr.widget.ListItem;
import org.mtr.widget.SlotBackgroundComponent;

import java.awt.*;

/**
 * Elementa screen listing the live timetable conflicts reported by the simulation core:
 * every vehicle currently considered stuck on a jammed route, with its route, position and
 * how long it has been stuck. Opened through {@code /mtr conflicts}
 * ({@link org.mtr.packet.PacketFetchConflicts}); re-run the command to refresh.
 */
public final class ConflictsScreen extends WindowBase {

	private final ObjectArrayList<SimulationConflicts.Conflict> conflicts;
	private final ListComponent<DashboardListItem> listComponent;

	public ConflictsScreen(ObjectArrayList<SimulationConflicts.Conflict> conflicts) {
		this.conflicts = conflicts;

		final BackgroundComponent backgroundComponent = new BackgroundComponent(getWindow(), ObjectImmutableList.of());
		new UIWrappedText(TranslationProvider.GUI_MTR_CONFLICTS.getString(), false)
				.setChildOf(backgroundComponent)
				.setWidth(new RelativeConstraint())
				.setColor(new Color(GuiHelper.MINECRAFT_GUI_TITLE_TEXT_COLOR));

		final SlotBackgroundComponent slotBackgroundComponent = (SlotBackgroundComponent) new SlotBackgroundComponent()
				.setChildOf(backgroundComponent)
				.setY(new SiblingConstraint(GuiHelper.DEFAULT_PADDING))
				.setWidth(new RelativeConstraint())
				.setHeight(new SubtractiveConstraint(new FillConstraint(), new PixelConstraint(GuiHelper.DEFAULT_PADDING)));

		listComponent = GuiHelper.createListComponent(slotBackgroundComponent);
	}

	@Override
	public void onTick() {
		super.onTick();

		final ObjectArrayList<ListItem<DashboardListItem>> listItems = new ObjectArrayList<>();
		if (conflicts.isEmpty()) {
			final DashboardListItem emptyItem = new DashboardListItem(0, TranslationProvider.GUI_MTR_CONFLICTS_EMPTY.getString(), Color.GREEN.getRGB());
			listItems.add(ListItem.createChild(
					(drawing, x, y) -> {
					},
					null,
					GuiHelper.DEFAULT_PADDING + GuiHelper.MINECRAFT_FONT_SIZE,
					emptyItem,
					emptyItem.getName(true),
					new ObjectArrayList<>()
			));
		} else {
			conflicts.forEach(conflict -> {
				final Color color = conflict.routeColor == 0 ? Color.RED : new Color(conflict.routeColor);
				final String text = String.format("%s | %s | (%.0f, %.0f, %.0f) | %s",
						conflict.routeName.isEmpty() ? "-" : conflict.routeName,
						conflict.vehicleName.isEmpty() ? String.valueOf(conflict.vehicleId) : conflict.vehicleName,
						conflict.x, conflict.y, conflict.z,
						TranslationProvider.GUI_MTR_CONFLICTS_STOPPED.getString(conflict.stoppedMillis / 60000)
				);
				final DashboardListItem dashboardListItem = new DashboardListItem(conflict.vehicleId, text, color.getRGB());
				listItems.add(ListItem.createChild(
						(drawing, x, y) -> drawing.setVerticesWH(x + GuiHelper.DEFAULT_PADDING, y + GuiHelper.DEFAULT_PADDING, GuiHelper.MINECRAFT_FONT_SIZE, GuiHelper.MINECRAFT_FONT_SIZE).setColor(color).draw(),
						null,
						GuiHelper.DEFAULT_PADDING + GuiHelper.MINECRAFT_FONT_SIZE,
						dashboardListItem,
						dashboardListItem.getName(true),
						new ObjectArrayList<>()
				));
			});
		}

		listComponent.setData(listItems);
	}
}
