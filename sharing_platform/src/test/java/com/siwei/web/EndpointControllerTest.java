package com.siwei.web;

import com.siwei.endpoint.EndpointService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EndpointControllerTest {
    private final EndpointService service = mock(EndpointService.class);
    private final org.springframework.test.web.servlet.MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new EndpointController(service, null, null, null, 2000)).build();

    @Test void editsAnExistingConnectionUsingItsPathId() throws Exception {
        mvc.perform(edit()).andExpect(status().is3xxRedirection());
        verify(service).saveConnection(eq("local-ftps"), argThat(form -> form.revision == 2 && !form.passive));
    }

    @Test void rejectsAnIdSuppliedInTheFormBody() throws Exception {
        mvc.perform(edit().param("id", "other")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test void rejectsDirectoriesSubmittedToConnectionForm() throws Exception {
        mvc.perform(edit().param("writeRoot", "/data")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    private static MockHttpServletRequestBuilder edit() {
        return post("/config/endpoints/{id}", "local-ftps").param("revision", "2")
                .param("name", "Local FTPS").param("protocol", "FTPS").param("host", "127.0.0.1")
                .param("port", "21").param("username", "tester").param("passive", "false");
    }
}
