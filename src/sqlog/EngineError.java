package sqlog;

/** enum SQLogEngineError ใน engine.hpp */
public enum EngineError {
    FILE_NOT_FOUND("file not found"),
    FOLDER_NOT_FOUND("folder not found"),
    ERROR_TYPE("path is a directory"),
    NOT_OPEN("not open"),
    SUCCESS("success"),
    INVALID_GRAMMAR("invalid grammar"),
    INVALID_INPUT("file is not in [Tag] [time] [config] \"content\" format"),
    ERROR_AST("bad log line (missing tag/time/config)"),
    RUNTIME_ERROR("runtime error");   // query ผิดตอนรัน เช่น regex พัง, id ไม่ใช่ตัวเลข

    private final String description;

    EngineError(String description) { this.description = description; }

    /** เทียบเท่า sqErrorName() */
    public String describe() { return description; }
}
