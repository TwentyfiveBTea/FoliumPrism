package io.foliumprism.workspace.platform.windows;

import io.foliumprism.workspace.exception.WorkspaceException;

import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_PATH;

/**
 * 只接收普通本地盘符路径。在调用系统接口前排除设备名、网络路径、备用数据流及歧义别名
 */
final class WindowsPath {

    private static final Pattern DRIVE = Pattern.compile("[A-Za-z]:\\\\");
    private static final Pattern INVALID_CHARACTER = Pattern.compile("[\\x00-\\x1F<>:\"/\\\\|?*]");
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³]) *(?:\\..*)?");
    private static final Pattern SHORT_NAME = Pattern.compile("~[0-9]+(?:\\.|$)");

    private WindowsPath() {}

    static void validate(String path) throws WorkspaceException {
        if (!DRIVE.matcher(path).lookingAt()) {
            throw new WorkspaceException(INVALID_PATH);
        }
        for (String part : path.substring(3).split("\\\\", -1)) {
            validateComponent(part);
        }
    }

    static void validateComponent(String part) throws WorkspaceException {
        if (part.isBlank() || part.endsWith(".") || part.endsWith(" ") || INVALID_CHARACTER.matcher(part).find()
                || RESERVED.matcher(part).matches() || SHORT_NAME.matcher(part).find()) {
            throw new WorkspaceException(INVALID_PATH);
        }
    }
}
