package com.harucut.media.compose;

// 실제 Lambda Destination 통지에서 가져온 모양. 우리가 안 쓰는 필드(version·timestamp·functionArn·responseContext)를
// 일부러 남겨 둔다 — 그것들이 있어도 파싱이 되어야 한다.
// requestPayload 는 우리가 invoke 에 실어 보낸 바이트가 그대로 돌아온 것이다 — AWS 가 다시 직렬화하지 않는다
final class ComposeNotifications {

    static final Long JOB_ID = 231L;
    static final String RESULT_KEY = "uploads/users/abc/fourcuts/job-231.png";
    static final String THUMB_KEY = "uploads/users/abc/fourcuts/job-231-thumb.jpg";

    private ComposeNotifications() {
    }

    /** @param tail requestPayload 뒤에 붙는 나머지 필드(responseContext·responsePayload) — JSON 조각 */
    static String json(String condition, int invokeCount, String tail) {
        return """
                {
                  "version": "1.0",
                  "timestamp": "2026-08-21T07:11:02.082Z",
                  "requestContext": {
                    "requestId": "b57694bf-8ef0-42e4-aac7-c6997d00c6c2",
                    "functionArn": "arn:aws:lambda:ap-northeast-2:123456789012:function:harucut-compose:$LATEST",
                    "condition": "%s",
                    "approximateInvokeCount": %d
                  },
                  "requestPayload": {
                    "bucket": "harucuts3",
                    "jobId": 231,
                    "spec": {
                      "canvasWidth": 400,
                      "canvasHeight": 1200,
                      "background": { "type": "COLOR", "value": "#FFFFFF" },
                      "slots": [
                        { "x": 0, "y": 0,   "width": 400, "height": 300 },
                        { "x": 0, "y": 300, "width": 400, "height": 300 },
                        { "x": 0, "y": 600, "width": 400, "height": 300 },
                        { "x": 0, "y": 900, "width": 400, "height": 300 }
                      ],
                      "cellCutouts": [false, false, false, false],
                      "layers": []
                    },
                    "sourceKeys": [
                      "uploads/users/abc/1.jpg", "uploads/users/abc/2.jpg",
                      "uploads/users/abc/3.jpg", "uploads/users/abc/4.jpg"
                    ],
                    "resultKey": "%s",
                    "thumbnailKey": "%s"
                  },
                  %s
                }
                """.formatted(condition, invokeCount, RESULT_KEY, THUMB_KEY, tail);
    }
}
