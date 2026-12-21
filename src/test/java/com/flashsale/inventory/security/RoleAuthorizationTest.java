package com.flashsale.inventory.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.flashsale.inventory.TestcontainersConfiguration;
import com.flashsale.inventory.entity.Role;
import com.flashsale.inventory.repository.UserRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class RoleAuthorizationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    private MockMvc mvc;

    @BeforeEach
    void setup(@Autowired WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @ParameterizedTest(name = "anonymous = {0}")
    @ValueSource(booleans = {true, false})
    void rejectsAllManagementWritesWithoutChangingData(boolean anonymous) throws Exception {
        HttpHeaders headers = anonymous ? new HttpHeaders() : login(false);
        ResultMatcher denied = anonymous ? status().isUnauthorized() : status().isForbidden();
        String name = UUID.randomUUID().toString();
        Long product = jdbc.queryForObject(
                "INSERT INTO product(product_name) VALUES (?) RETURNING id", Long.class, name);
        String body = productBody(name + "-new");

        mvc.perform(post("/products").headers(headers).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(denied);
        mvc.perform(put("/products/{id}", product).headers(headers).contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(denied);
        mvc.perform(delete("/products/{id}", product).headers(headers)).andExpect(denied);
        assertThat(jdbc.queryForObject("SELECT product_name FROM product WHERE id = ?", String.class, product))
                .isEqualTo(name);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product WHERE product_name = ?", Integer.class,
                name + "-new")).isZero();

        mvc.perform(post("/inventory").headers(headers).contentType(MediaType.APPLICATION_JSON)
                .content(inventoryBody(product))).andExpect(denied);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory WHERE product_id = ?", Integer.class,
                product)).isZero();
        Long inventory = jdbc.queryForObject(
                "INSERT INTO inventory(product_id, stock_quantity) VALUES (?, 5) RETURNING id", Long.class, product);
        mvc.perform(delete("/inventory/{id}", inventory).headers(headers)).andExpect(denied);
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM inventory WHERE id = ?", Integer.class,
                inventory)).isEqualTo(5);
    }

    @Test
    void adminCanManageProductsAndInventoryAndUserCanReadBoth() throws Exception {
        HttpHeaders admin = login(true);
        HttpHeaders user = login(false);
        long product = send(post("/products"), admin, productBody("Original"), status().isCreated())
                .get("id").asLong();
        send(put("/products/{id}", product), admin, productBody("Updated"), status().isOk());
        long inventory = send(post("/inventory"), admin, inventoryBody(product), status().isCreated())
                .get("id").asLong();
        mvc.perform(get("/products/{id}", product).headers(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.productName").value("Updated"));
        mvc.perform(get("/inventory/{id}", inventory).headers(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.stockQuantity").value(5));
        mvc.perform(delete("/inventory/{id}", inventory).headers(admin)).andExpect(status().isOk());
        mvc.perform(delete("/products/{id}", product).headers(admin)).andExpect(status().isOk());
        mvc.perform(get("/inventory/{id}", inventory).headers(user)).andExpect(status().isNotFound());
        mvc.perform(get("/products/{id}", product).headers(user)).andExpect(status().isNotFound());
    }

    @Test
    void registrationCannotGrantAdminRole() throws Exception {
        String username = UUID.randomUUID().toString();
        String body = """
                {"username":"%s","password":"test-password","role":"ADMIN"}
                """.formatted(username);
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        assertThat(users.findByUsername(username).orElseThrow().getRole()).isEqualTo(Role.USER);
    }

    private HttpHeaders login(boolean admin) throws Exception {
        String username = UUID.randomUUID().toString();
        String credentials = """
                {"username":"%s","password":"test-password"}
                """.formatted(username);
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isCreated());
        if (admin) {
            jdbc.update("UPDATE users SET role = 'ADMIN' WHERE username = ?", username);
        }
        HttpHeaders headers = new HttpHeaders();
        JsonNode response = send(post("/auth/login"), headers, credentials, status().isOk());
        headers.setBearerAuth(response.get("token").asString());
        return headers;
    }

    private JsonNode send(MockHttpServletRequestBuilder request, HttpHeaders headers, String body,
            ResultMatcher expected) throws Exception {
        String response = mvc.perform(request.headers(headers).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(expected).andReturn().getResponse().getContentAsString();
        return mapper.readTree(response);
    }

    private String productBody(String name) {
        return """
                {"productName":"%s"}
                """.formatted(name);
    }

    private String inventoryBody(long product) {
        return """
                {"productId":%d,"stockQuantity":5}
                """.formatted(product);
    }
}
