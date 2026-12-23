package org.mtr.tool;

import org.mtr.cache.GenericStringCache;
import org.mtr.core.data.NameColorDataBase;
import org.mtr.generated.lang.TranslationProvider;

/**
 * String and data transformation utilities for UI display.
 * Handles name fallbacks (untitled placeholders), station exit name parsing with caching.
 */
public final class DataHelper {

	private static final GenericStringCache<String[]> STATION_EXIT_NAME_SPLIT_CACHE = new GenericStringCache<>(30000, false);

	public static String formatNameOnly(String name) {
		return name.replace("|", " ");
	}

	public static String getNameOrUntitled(NameColorDataBase nameColorDataBase) {
		return getNameOrUntitled(nameColorDataBase.getName());
	}

	public static String getNameOrUntitled(String name) {
		return name.isEmpty() ? TranslationProvider.GUI_MTR_UNTITLED.getString() : name;
	}

	public static String[] getSplitStationExitName(String stationExitName) {
		return STATION_EXIT_NAME_SPLIT_CACHE.get(stationExitName, () -> splitStationExitName(stationExitName));
	}

	private static String[] splitStationExitName(String stationExitName) {
		// Split into the identifier drawn large and the sub-number drawn small and raised.
		// Previously the split happened at the first change of character class, so a
		// mixed-case name like "Exit 1" became "E" + "xit 1". Keep the whole leading word
		// (letters of any case, or digits) as the identifier and put the remainder into
		// the sub-part, dropping the separating whitespace.
		if (stationExitName.isEmpty()) {
			return new String[]{"", ""};
		}
		final int firstType = Character.isLetter(stationExitName.charAt(0)) ? 1 : Character.isDigit(stationExitName.charAt(0)) ? 2 : 0;
		if (firstType != 0) {
			int split = 1;
			while (split < stationExitName.length()) {
				final char c = stationExitName.charAt(split);
				final boolean same = firstType == 1 ? Character.isLetter(c) : Character.isDigit(c);
				if (!same) {
					break;
				}
				split++;
			}
			return new String[]{stationExitName.substring(0, split), stationExitName.substring(split).stripLeading()};
		}
		return new String[]{stationExitName.substring(0, 1), stationExitName.substring(1).stripLeading()};
	}

	private static int getCharType(char c) {
		if (Character.isDigit(c)) {
			return 1;
		} else if (Character.isEmoji(c)) {
			return 2;
		} else if (Character.isUpperCase(c)) {
			return 3;
		} else if (Character.isLowerCase(c)) {
			return 4;
		} else if (Character.isAlphabetic(c)) {
			return 5;
		} else {
			return 6;
		}
	}
}
