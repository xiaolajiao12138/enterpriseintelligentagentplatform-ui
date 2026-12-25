package com.shenzhenenergy.newplatform.core;

import org.slf4j.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.*;
import org.springframework.web.bind.support.WebExchangeBindException;
import java.util.*;

/** 统一错误语义；不把数据库/模型错误转换为成功空列表。 */
@RestControllerAdvice
public class ApiErrorHandler {
    private static final Logger LOG=LoggerFactory.getLogger(ApiErrorHandler.class);
    /** 返回明确业务错误，正文只含安全提示与追踪ID。 */
    @ExceptionHandler(ApiException.class) public ResponseEntity<Map<String,Object>> api(ApiException ex,ServerWebExchange exchange){return ResponseEntity.status(ex.status()).body(body(ex.code(),ex.getMessage(),exchange));}
    /** 校验错误不泄露原始请求内容。 */
    @ExceptionHandler({WebExchangeBindException.class,org.springframework.web.server.ServerWebInputException.class}) public ResponseEntity<Map<String,Object>> invalid(Exception ex,ServerWebExchange exchange){return ResponseEntity.badRequest().body(body("VALIDATION_FAILED","请求字段或格式不合法",exchange));}
    /** 保留路由、请求方法、协商格式等HTTP状态，不将客户端协议错误报告为服务故障。 */
    @ExceptionHandler(ResponseStatusException.class) public ResponseEntity<Map<String,Object>> protocol(ResponseStatusException ex,ServerWebExchange exchange){int status=ex.getStatusCode().value();String code=switch(status){case 404->"NOT_FOUND";case 405->"METHOD_NOT_ALLOWED";case 406->"NOT_ACCEPTABLE";case 413->"PAYLOAD_TOO_LARGE";case 415->"UNSUPPORTED_MEDIA_TYPE";default->"HTTP_REQUEST_FAILED";};HttpStatus known=HttpStatus.resolve(status);String message=known==null?"HTTP请求无法处理":known.getReasonPhrase();return ResponseEntity.status(ex.getStatusCode()).headers(ex.getHeaders()).contentType(MediaType.APPLICATION_JSON).body(body(code,message,exchange));}
    /** 意外异常记录类型和完整堆栈，返回稳定错误码。 */
    @ExceptionHandler(Exception.class) public ResponseEntity<Map<String,Object>> failure(Exception ex,ServerWebExchange exchange){LOG.error("request failed traceId={} errorType={} reason={}",exchange.getAttribute("traceId"),ex.getClass().getSimpleName(),ex.getMessage(),ex);return ResponseEntity.internalServerError().body(body("INTERNAL_ERROR","服务处理失败，请按追踪ID查看日志",exchange));}
    private Map<String,Object> body(String code,String message,ServerWebExchange e){return Map.of("code",code,"message",message,"traceId",Objects.toString(e.getAttribute("traceId"),UUID.randomUUID().toString()));}
}
