package com.harucut.config.openapi;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.tags.Tag;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("OpenApiTagCustomizer — 그룹 문서에 쓰는 태그만 남긴다")
class OpenApiTagCustomizerTest {

    private final OpenApiTagCustomizer customizer = new OpenApiTagCustomizer();

    @Test
    @DisplayName("오퍼레이션이 쓰는 태그만 선언 순서대로 남긴다 — 태그 없는 오퍼레이션이 섞여 있어도 된다")
    void keepsUsedTagsInDeclaredOrder() {
        OpenAPI openAPI = new OpenAPI()
                .tags(new ArrayList<>(List.of(new Tag().name("공지"), new Tag().name("결제"), new Tag().name("프레임"))))
                .paths(new Paths()
                        .addPathItem("/a", new PathItem().get(new Operation().addTagsItem("프레임")).post(new Operation()))
                        .addPathItem("/b", new PathItem().get(new Operation().addTagsItem("공지"))));

        customizer.customise(openAPI);

        assertThat(openAPI.getTags()).extracting(Tag::getName).containsExactly("공지", "프레임");
    }

    @Test
    @DisplayName("태그 선언이 없거나 경로가 없는 문서는 그대로 둔다")
    void leavesSparseDocuments() {
        OpenAPI noTags = new OpenAPI().paths(new Paths().addPathItem("/a", new PathItem().get(new Operation().addTagsItem("공지"))));
        customizer.customise(noTags);
        assertThat(noTags.getTags()).isNull();

        OpenAPI noPaths = new OpenAPI().tags(new ArrayList<>(List.of(new Tag().name("공지"))));
        customizer.customise(noPaths);
        assertThat(noPaths.getTags()).extracting(Tag::getName).containsExactly("공지");
    }
}
