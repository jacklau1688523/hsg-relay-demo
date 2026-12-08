package com.hsg.relay.provider;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// 合作方管理接口的 HTTP 契约：删除只接受 DELETE 动词，版本号从查询参数读取，校验失败返回 400 + error
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ProviderManagementControllerTest {
    @Autowired
    MockMvc mvc;
    @Autowired
    ProviderManagementService service;

    @Test
    void deleteRequiresTheVersionAsQueryParameterAndReportsRejectsAs400() throws Exception {
        var created = service.create(new ProviderManagementService.Input("PROV-API", "测试合作方", "OTHER_BANK", "NOT_LIVE", "API", true, 20,
                null, null, null, null, null, List.of("LOCAL_CLEARING"), null));
        String version = String.valueOf(created.provider().version);

        mvc.perform(get("/api/provider-management/PROV-API/impact")).andExpect(status().isOk())
                .andExpect(jsonPath("$.capabilities").value(1)).andExpect(jsonPath("$.reaches").value(0));
        mvc.perform(delete("/api/provider-management/PROV-API")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方版本已变化，请刷新后重试"));
        mvc.perform(delete("/api/provider-management/PROV-API").param("version", "99")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方版本已变化，请刷新后重试"));
        mvc.perform(post("/api/provider-management/PROV-API").param("version", version)).andExpect(status().isMethodNotAllowed());

        mvc.perform(delete("/api/provider-management/PROV-API").param("version", version)).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("PROV-API")).andExpect(jsonPath("$.deleted").value(true));

        mvc.perform(get("/api/provider-management/PROV-API")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方不存在"));
        mvc.perform(get("/api/provider-management/PROV-API/impact")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方不存在"));
        mvc.perform(delete("/api/provider-management/PROV-API").param("version", version)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方不存在"));
    }

    // 改编码：请求仍提交到旧编码的地址、编码在请求体里；rename-impact 只计数，新编码不可用时 400 + error
    @Test
    void renameGoesThroughTheOldCodeAddressAndReportsImpactAsCounts() throws Exception {
        var created = service.create(new ProviderManagementService.Input("PROV-API", "测试合作方", "OTHER_BANK", "NOT_LIVE", "API", true, 20,
                null, null, null, null, null, List.of("LOCAL_CLEARING"), null));
        String version = String.valueOf(created.provider().version);

        mvc.perform(get("/api/provider-management/PROV-API/rename-impact").param("to", "PROV-API2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.capabilities").value(1)).andExpect(jsonPath("$.appetites").value(0)).andExpect(jsonPath("$.reaches").value(0));
        mvc.perform(get("/api/provider-management/PROV-API/rename-impact").param("to", "PROV-T1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方编码已存在"));
        mvc.perform(get("/api/provider-management/PROV-API/rename-impact").param("to", "TREASURY")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方编码不能为 TREASURY：它在外汇窗口里代表司库，不属于任何一家合作方"));
        mvc.perform(get("/api/provider-management/PROV-API/rename-impact")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/provider-management/PROV-MISSING/rename-impact").param("to", "PROV-API2")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方不存在"));

        mvc.perform(put("/api/provider-management/PROV-API").contentType(MediaType.APPLICATION_JSON).content("""
                {"code":"PROV-API2","name":"测试合作方","providerType":"OTHER_BANK","status":"NOT_LIVE","channel":"API","fundingCheckEnabled":true,
                 "priority":20,"bic":null,"nostroAccount":null,"glCode":null,"relationshipOwner":null,"appetiteReviewDate":null,
                 "capabilityTags":["LOCAL_CLEARING"],"version":%s}
                """.formatted(version))).andExpect(status().isOk())
                .andExpect(jsonPath("$.provider.code").value("PROV-API2"))
                .andExpect(jsonPath("$.provider.version").value(Integer.parseInt(version) + 1));

        mvc.perform(get("/api/provider-management/PROV-API")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("合作方不存在"));
        mvc.perform(get("/api/provider-management/PROV-API2")).andExpect(status().isOk()).andExpect(jsonPath("$.provider.code").value("PROV-API2"));
        mvc.perform(get("/api/provider-management/PROV-API2/audit")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].operation").value("RENAME_SYNC")).andExpect(jsonPath("$[1].operation").value("RENAME"));
    }

    // 编码最长 16 位：新增和改编码（rename-impact / PUT）都收 16 位，17 位返回 400 + error
    @Test
    void sixteenCharacterCodesAreAcceptedAndLongerOnesAreRejected() throws Exception {
        String sixteen = "PROV-12345678901", target = "PROV-ABCDEFGHIJK", seventeen = "PROV-123456789012";
        String body = """
                {"code":"%s","name":"测试合作方","providerType":"OTHER_BANK","status":"NOT_LIVE","channel":"API","fundingCheckEnabled":true,
                 "priority":20,"bic":null,"nostroAccount":null,"glCode":null,"relationshipOwner":null,"appetiteReviewDate":null,
                 "capabilityTags":["LOCAL_CLEARING"],"version":%s}
                """;
        mvc.perform(post("/api/provider-management").contentType(MediaType.APPLICATION_JSON).content(body.formatted(sixteen, "null")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.provider.code").value(sixteen));
        // 改编码要带页面加载时的版本号
        String version = String.valueOf(service.get(sixteen).provider().version);

        mvc.perform(get("/api/provider-management/" + sixteen + "/rename-impact").param("to", target)).andExpect(status().isOk())
                .andExpect(jsonPath("$.capabilities").value(1));
        mvc.perform(get("/api/provider-management/" + sixteen + "/rename-impact").param("to", seventeen)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方编码须为1–16位大写字母、数字、下划线或短横线"));
        mvc.perform(post("/api/provider-management").contentType(MediaType.APPLICATION_JSON).content(body.formatted(seventeen, "null")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方编码须为1–16位大写字母、数字、下划线或短横线"));
        mvc.perform(put("/api/provider-management/" + sixteen).contentType(MediaType.APPLICATION_JSON).content(body.formatted(seventeen, version)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("合作方编码须为1–16位大写字母、数字、下划线或短横线"));

        mvc.perform(put("/api/provider-management/" + sixteen).contentType(MediaType.APPLICATION_JSON).content(body.formatted(target, version)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.provider.code").value(target));
        mvc.perform(get("/api/provider-management/" + sixteen)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/provider-management/" + target)).andExpect(status().isOk()).andExpect(jsonPath("$.provider.code").value(target));
    }
}
