package com.att.config;

import com.att.common.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import java.time.format.DateTimeParseException;

/**
 * 全局异常兜底：把常见参数错误转成可读的400，其余异常统一500并记录日志
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result<?> typeMismatch(MethodArgumentTypeMismatchException e) {
        return Result.fail(400, "参数格式错误: " + e.getName());
    }

    @ExceptionHandler({DateTimeParseException.class})
    public Result<?> badDate(DateTimeParseException e) {
        return Result.fail(400, "日期/时间格式不正确");
    }

    @ExceptionHandler(NumberFormatException.class)
    public Result<?> badNumber(NumberFormatException e) {
        return Result.fail(400, "数字格式不正确");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Result<?> badArgument(IllegalArgumentException e) {
        return Result.fail(400, e.getMessage() == null ? "参数不合法" : e.getMessage());
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result<?> missingParam(MissingServletRequestParameterException e) {
        return Result.fail(400, "缺少必填参数: " + e.getParameterName());
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public Result<?> missingHeader(MissingRequestHeaderException e) {
        return Result.fail(401, "缺少请求头: " + e.getHeaderName());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<?> badBody(HttpMessageNotReadableException e) {
        return Result.fail(400, "请求体格式错误");
    }

    /** 未知接口：返回 HTTP 404，避免被兜底成 500 并在日志刷 error */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public org.springframework.http.ResponseEntity<Result<?>> noRoute(Exception e) {
        return org.springframework.http.ResponseEntity.status(404).body(Result.fail(404, "接口或资源不存在"));
    }

    /** 请求方法不被支持（如 GET 接口用 PUT 调用）：返回 HTTP 405 */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public org.springframework.http.ResponseEntity<Result<?>> badMethod(HttpRequestMethodNotSupportedException e) {
        return org.springframework.http.ResponseEntity.status(405)
            .body(Result.fail(405, "不支持的请求方法: " + e.getMethod()));
    }

    /**
     * 数据库唯一约束冲突（含 SQLite 驱动包装为 UncategorizedSQLException 的形态，参照节假日日期重复）。
     * 业务层已有明确判断的（如部门重名、考勤号占用）会先返回 400；这里兜住并发或漏判场景，
     * 统一给前端可读的 400 而不是 500。
     */
    @ExceptionHandler({org.springframework.dao.DuplicateKeyException.class,
                       org.springframework.jdbc.UncategorizedSQLException.class})
    public Result<?> duplicateKey(Exception e) {
        log.warn("数据库约束冲突: {}", e.getMessage());
        return Result.fail(400, "数据重复或与已有记录冲突，请检查后重试（如日期/编号已存在）");
    }

    /** 上传请求不是 multipart/form-data：客户端误导性错误，返回 400 而不是兜底 500 */
    @ExceptionHandler(org.springframework.web.multipart.MultipartException.class)
    public Result<?> badMultipart(org.springframework.web.multipart.MultipartException e) {
        if (e instanceof org.springframework.web.multipart.MaxUploadSizeExceededException
            || (e.getCause() instanceof org.springframework.web.multipart.MaxUploadSizeExceededException)) {
            log.warn("上传文件超过大小限制: {}", e.getMessage());
            return Result.fail(413, "上传文件超过大小限制（单文件与单次请求最大 50MB）");
        }
        log.warn("非 multipart 上传请求: {}", e.getMessage());
        return Result.fail(400, "请使用 multipart/form-data 上传文件");
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public Result<?> uploadTooLarge(org.springframework.web.multipart.MaxUploadSizeExceededException e) {
        log.warn("上传文件超过大小限制: {}", e.getMessage());
        return Result.fail(413, "上传文件超过大小限制（单文件与单次请求最大 50MB）");
    }

    @ExceptionHandler(Exception.class)
    public Result<?> unexpected(Exception e) {
        log.error("未处理异常", e);
        return Result.fail(500, "服务器内部错误，请查看后台日志");
    }
}
