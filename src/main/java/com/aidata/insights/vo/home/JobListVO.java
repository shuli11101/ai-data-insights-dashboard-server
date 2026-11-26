package com.aidata.insights.vo.home;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import java.util.List;

/**
 * 岗位列表结果
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "岗位列表结果")
public class JobListVO {

    @Schema(description = "当前页岗位")
    private List<JobPositionVO> list;

    @Schema(description = "总条数", example = "24014")
    private long total;

    @Schema(description = "本轮浏览的随机种子，翻页时原样带回，否则每页顺序会变",
            example = "1723456789")
    private Long seed;
}
