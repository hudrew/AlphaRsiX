package com.quant.alpharsix.server.framework.aop;

import com.quant.alpharsix.server.framework.web.TraceIdFilter;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * AspectJ around advice recording structured audit trails for configuration, MT5 switch, and batch operations.
 */
@Slf4j
@Aspect
@Component
public class AuditLogAspect {

    @Around("@annotation(auditLog)")
    public Object recordAudit(ProceedingJoinPoint pjp, AuditLog auditLog) throws Throwable {
        long startNs = System.nanoTime();
        String traceId = TraceIdFilter.currentTraceId();
        try {
            Object result = pjp.proceed();
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.info("[AUDIT] module={} action={} status=OK elapsedMs={} traceId={}",
                    auditLog.module(), auditLog.action(), elapsedMs, traceId == null ? "-" : traceId);
            return result;
        } catch (Throwable ex) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.warn("[AUDIT] module={} action={} status=FAIL elapsedMs={} traceId={} errorType={}",
                    auditLog.module(), auditLog.action(), elapsedMs, traceId == null ? "-" : traceId, ex.getClass().getSimpleName());
            throw ex;
        }
    }
}
