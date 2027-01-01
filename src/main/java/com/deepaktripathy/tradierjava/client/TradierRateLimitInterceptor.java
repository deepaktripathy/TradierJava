package com.deepaktripathy.tradierjava.client;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Code improved from Jemini query.
 *  
 * @author Deepak Tripathy
 *
 */
public class TradierRateLimitInterceptor implements Interceptor {
   private static final Pattern EXPIRES_PATTERN = Pattern.compile("Expires\\s+(\\d+)");
   private static final int MAX_RETRIES = 3;

   // Shared across all threads using this interceptor instance
   private final AtomicLong blockedUntilMillis = new AtomicLong(0);

   @Override
   public Response intercept(Chain chain) throws IOException {
      Request request = chain.request();

      for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
         // 1. Pre-flight check: Wait if another thread already triggered a rate-limit pause
         waitIfBlocked();

         Response response = chain.proceed(request);

         // 2. Proactive pacing: Update shared block window when remaining quota is low
         Long avail = parseLongSafe(response.header("X-Ratelimit-Available"));
         Long expiry = parseLongSafe(response.header("X-Ratelimit-Expiry"));
         if (avail != null && avail <= 3 && expiry != null) {
            updateBlockWindow(expiry);
         }

         // 3. Reactive handling: Catch Quota Violation (400/429) or transient 5xx errors
         int code = response.code();
         if (code == 400 || code == 429) {
            String bodySnippet = response.peekBody(1024).string();
            if (bodySnippet.contains("Quota Violation")) {
               if (attempt == MAX_RETRIES) {
                  return response; // Let caller handle after exhausting retries
               }
               Matcher matcher = EXPIRES_PATTERN.matcher(bodySnippet);
               long resumeTime = matcher.find()
                     ? Long.parseLong(matcher.group(1))
                           : System.currentTimeMillis() + 5000;

               response.close();
               updateBlockWindow(resumeTime);
               continue;
            }
         } else if ((code == 502 || code == 503 || code == 504) && attempt < MAX_RETRIES) {
            response.close();
            sleepMillis(backoffWithJitter(attempt));
            continue;
         }

         return response;
      }

      throw new IOException("Exhausted retries for " + request.url());
   }

   private void updateBlockWindow(long targetEpochMillis) {
      // Add 150-450ms random jitter so concurrent threads don't wake up simultaneously
      long jitter = ThreadLocalRandom.current().nextLong(150, 450);
      long candidate = targetEpochMillis + jitter;
      blockedUntilMillis.accumulateAndGet(candidate, Math::max);
   }

   private void waitIfBlocked() throws IOException {
      long waitTime = blockedUntilMillis.get() - System.currentTimeMillis();
      if (waitTime > 0) {
         // Cap max sleep at 65 seconds to protect against bad server timestamps
         sleepMillis(Math.min(waitTime, 65_000));
      }
   }

   private long backoffWithJitter(int attempt) {
      long base = (long) Math.pow(2, attempt) * 500L;
      return base + ThreadLocalRandom.current().nextLong(100, 400);
   }

   private Long parseLongSafe(String val) {
      if (val == null) return null;
      try {
         return Long.parseLong(val.trim());
      } catch (NumberFormatException e) {
         return null;
      }
   }

   private void sleepMillis(long millis) throws IOException {
      try {
         Thread.sleep(millis);
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
         throw new IOException("Interrupted while waiting for Tradier rate limit", e);
      }
   }
}
