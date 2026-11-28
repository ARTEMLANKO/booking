package org.example;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Configuration;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
class ApiAccess implements WebMvcConfigurer {
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                response.setHeader("Cache-Control", "no-store");
                Web.requireUser(request);
                if ("POST".equals(request.getMethod())) {
                    Web.verifyToken(request, request.getHeader("X-CSRF-Token"));
                }
                return true;
            }
        }).addPathPatterns("/api/**").excludePathPatterns("/api/session");
    }
}

@Controller
class Web {
    private static final String USER = "userId";
    private static final String TOKEN = "csrfToken";
    private final Accounts accounts;

    Web(Accounts accounts) {
        this.accounts = accounts;
    }

    @GetMapping("/")
    String home(HttpServletRequest request) {
        return user(request) == null ? "redirect:/login" : "redirect:/schedule";
    }

    @GetMapping({"/schedule", "/my-bookings"})
    String page(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (user(request) == null) {
            return "redirect:/login";
        }
        return "forward:/booking.html";
    }

    @GetMapping("/login")
    String loginPage(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return user(request) == null ? "forward:/booking.html" : "redirect:/schedule";
    }

    @GetMapping("/api/session")
    @ResponseBody
    ResponseEntity<Map<String, Object>> session(HttpServletRequest request) {
        HttpSession session = request.getSession();
        synchronized (session) {
            if (session.getAttribute(TOKEN) == null) {
                session.setAttribute(TOKEN, UUID.randomUUID().toString());
            }
            LocalDate today = LocalDate.now(Bookings.MOSCOW);
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(Map.of(
                    "authenticated", user(request) != null,
                    "csrfToken", session.getAttribute(TOKEN),
                    "today", today.toString(), "lastDate", today.plusDays(13).toString()));
        }
    }

    @PostMapping("/login")
    String login(@RequestParam String login, @RequestParam String password,
                 @RequestParam String csrfToken, HttpServletRequest request) {
        verifyToken(request, csrfToken);
        Long id = accounts.authenticate(login, password);
        if (id == null) {
            return "redirect:/login?error";
        }
        request.changeSessionId();
        HttpSession session = request.getSession(false);
        session.setAttribute(TOKEN, UUID.randomUUID().toString());
        session.setAttribute(USER, id);
        return "redirect:/schedule";
    }

    @PostMapping("/logout")
    String logout(@RequestParam String csrfToken, HttpServletRequest request) {
        verifyToken(request, csrfToken);
        request.getSession(false).invalidate();
        return "redirect:/login";
    }

    static long requireUser(HttpServletRequest request) {
        Long id = user(request);
        if (id == null) {
            throw new Bookings.Failure(HttpStatus.UNAUTHORIZED, "LOGIN_REQUIRED", "Войдите в систему.");
        }
        return id;
    }

    static void verifyToken(HttpServletRequest request, String token) {
        var session = request.getSession(false);
        if (session == null || token == null || !token.equals(session.getAttribute(TOKEN))) {
            throw new Bookings.Failure(HttpStatus.FORBIDDEN, "INVALID_SESSION_TOKEN",
                    "Обновите страницу и повторите действие.");
        }
    }

    private static Long user(HttpServletRequest request) {
        var session = request.getSession(false);
        return session == null ? null : (Long) session.getAttribute(USER);
    }
}

@RestController
@RequestMapping("/api")
class BookingApi {
    private final Bookings bookings;

    BookingApi(Bookings bookings) {
        this.bookings = bookings;
    }

    @GetMapping("/rooms")
    List<Bookings.Room> rooms() {
        return bookings.rooms();
    }

    @GetMapping("/schedule")
    Bookings.Schedule schedule(@RequestParam long roomId,
                               @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                               HttpServletRequest request) {
        return bookings.schedule(Web.requireUser(request), roomId, date);
    }

    @GetMapping("/bookings")
    List<Bookings.Booking> mine(HttpServletRequest request) {
        return bookings.mine(Web.requireUser(request));
    }

    @PostMapping("/bookings")
    @ResponseStatus(HttpStatus.CREATED)
    Bookings.Booking create(@RequestBody CreateBooking input, HttpServletRequest request) {
        return bookings.create(Web.requireUser(request), input.roomId(), input.slotStart());
    }

    @PostMapping("/bookings/{id}/cancel")
    Bookings.Booking cancel(@PathVariable long id, HttpServletRequest request) {
        return bookings.cancel(Web.requireUser(request), id);
    }

    record CreateBooking(Long roomId, LocalDateTime slotStart) {}
}

@RestControllerAdvice
class WebErrors {
    @ExceptionHandler(Bookings.Failure.class)
    ResponseEntity<Map<String, String>> bookingError(Bookings.Failure error) {
        return ResponseEntity.status(error.status).body(Map.of("code", error.code, "message", error.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            ServletRequestBindingException.class})
    ResponseEntity<Map<String, String>> badInput() {
        return ResponseEntity.badRequest().body(Map.of("code", "BAD_INPUT", "message", "Проверьте данные запроса."));
    }
}
