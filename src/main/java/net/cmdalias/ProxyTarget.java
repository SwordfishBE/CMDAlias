package net.cmdalias;

import java.util.regex.Pattern;

final class ProxyTarget {
	private static final String PREFIX = "@proxy:";
	private static final Pattern SERVER_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

	private ProxyTarget() {
	}

	static boolean matches(String command) {
		return command.startsWith(PREFIX);
	}

	static boolean isValid(String command) {
		return matches(command) && SERVER_NAME.matcher(server(command)).matches();
	}

	static String server(String command) {
		return command.substring(PREFIX.length());
	}
}
