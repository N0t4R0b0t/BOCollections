package com.bocollections.backend.exception;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GlobalExceptionHandlerTest {

    record Body(@NotBlank String name) {}

    @RestController
    static class StubController {
        @PostMapping(value = "/body", consumes = "application/json")
        String body(@Valid @RequestBody Body b) { return "ok"; }
        @GetMapping("/param")
        String param(@RequestParam int id) { return "ok"; }
        @GetMapping("/notfound") String nf() { throw new NotFoundException("nope"); }
        @GetMapping("/conflict") String cf() { throw new ConflictException("dup"); }
        @GetMapping("/forbidden") String fb() { throw new ForbiddenException("no"); }
        @GetMapping("/boom") String boom() { throw new IllegalStateException("secret detail"); }
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders.standaloneSetup(new StubController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator).build();
    }

    @Test
    void unsupportedMediaTypeIs415() throws Exception {
        mvc.perform(post("/body").contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.status").value(415)).andExpect(jsonPath("$.message").exists());
    }

    @Test
    void unreadableBodyIs400() throws Exception {
        mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{bad"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void wrongMethodIs405() throws Exception {
        mvc.perform(get("/body")).andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.status").value(405));
    }

    @Test
    void missingParameterIs400() throws Exception {
        mvc.perform(get("/param")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").exists());
    }

    @Test
    void typeMismatchIs400() throws Exception {
        mvc.perform(get("/param").param("id", "abc")).andExpect(status().isBadRequest());
    }

    @Test
    void validationIs400WithFieldMessage() throws Exception {
        mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("name: ")));
    }

    @Test
    void unmappedPathIs404() throws Exception {
        mvc.perform(get("/nothing-here")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Not found"));
    }

    @Test
    void projectExceptionsKeepTheirStatus() throws Exception {
        mvc.perform(get("/notfound")).andExpect(status().isNotFound()).andExpect(jsonPath("$.message").value("nope"));
        mvc.perform(get("/conflict")).andExpect(status().isConflict());
        mvc.perform(get("/forbidden")).andExpect(status().isForbidden());
    }

    @Test
    void unexpectedExceptionIs500WithoutLeakingDetail() throws Exception {
        mvc.perform(get("/boom")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("Internal server error"));
    }
}
