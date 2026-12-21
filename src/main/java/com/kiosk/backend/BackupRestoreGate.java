package com.kiosk.backend;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Drain existing API requests before restoring and reject new requests until it finishes. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
final class BackupRestoreGate extends OncePerRequestFilter {
  private static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock(true);

  static boolean tryBackgroundWork() { return LOCK.readLock().tryLock(); }
  static void finishBackgroundWork() { LOCK.readLock().unlock(); }
  static boolean tryRestore() throws InterruptedException { return LOCK.writeLock().tryLock(15, TimeUnit.SECONDS); }
  static void finishRestore() { LOCK.writeLock().unlock(); }

  @Override protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/api/v1/")
        || ("POST".equals(request.getMethod()) && UploadedBackupController.RESTORE_PATH.equals(request.getRequestURI()));
  }

  @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var lock = LOCK.readLock();
    boolean acquired;
    try { acquired = lock.tryLock(0, TimeUnit.SECONDS); }
    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); acquired = false; }
    if (!acquired) {
      response.setStatus(503);
      response.setHeader("Cache-Control", "no-store");
      response.setContentType("application/json");
      response.getWriter().write("{\"message\":\"Database maintenance is in progress. Please try again shortly.\"}");
      return;
    }
    try { chain.doFilter(request,response); }
    finally { lock.unlock(); }
  }
}
