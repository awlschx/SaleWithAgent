package com.chx.saleswithagent.Common;

import com.chx.saleswithagent.Result.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;


@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {
    //异常路由处理
    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result> handleBizException(BizException e){
        // 自定义 message 优先（如“商品「X」库存不足”），没有才回退到错误码默认文案
        String message = (e.getMessage() == null || e.getMessage().isBlank())
                ? e.getErrorCode().getMessage()
                : e.getMessage();
        return  ResponseEntity
                .status(400)
                .body(Result.fail(e.getErrorCode().getCode(), message));
    }


    //静态资源不存在（含浏览器 DevTools 探测请求），安静返回 404 即可
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result> handleNoResourceFound(NoResourceFoundException e){
        log.debug("Static resource not found: {}", e.getResourcePath());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Result.fail(404,"资源不存在"));
    }


    //兜底异常处理
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result> handleother(Exception e){
        log.error(e.getMessage(),e);
        return ResponseEntity.status(400)
                .body(Result.fail(400,"未知异常"));

    }
}
