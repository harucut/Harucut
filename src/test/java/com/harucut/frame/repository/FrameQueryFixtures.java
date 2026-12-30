package com.harucut.frame.repository;

import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.entity.Frame;
import com.harucut.frame.entity.FrameComponent;
import com.harucut.frame.enums.ComponentType;
import com.harucut.frame.enums.FrameType;
import com.harucut.user.entity.User;

// 프레임 리포지토리 쿼리 시험이 같이 쓰는 엔티티 — 컴포넌트 2개짜리 CLASSIC 프레임
final class FrameQueryFixtures {

    private FrameQueryFixtures() {
    }

    static Frame frameWithComponents(User user, int index) {
        return withTwoComponents(Frame.owned(user, "프레임" + index, "설명", "uploads/p" + index + ".png",
                FrameType.CLASSIC, new BackgroundAttributes.Color("#FFF")));
    }

    static Frame systemFrame(String title) {
        return withTwoComponents(Frame.system(title, "설명", "uploads/s.png",
                FrameType.CLASSIC, new BackgroundAttributes.Color("#FFF")));
    }

    private static Frame withTwoComponents(Frame frame) {
        for (int i = 1; i <= 2; i++) {
            frame.addComponent(FrameComponent.builder()
                    .source("uploads/c" + i + ".png").type(ComponentType.PHOTO).zIndex(i).build());
        }
        return frame;
    }
}
