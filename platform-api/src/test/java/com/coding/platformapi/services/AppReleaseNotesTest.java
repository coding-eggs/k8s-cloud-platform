package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.platformapi.models.AppReleasePreviewView.CommitMessage;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证长提交信息和补充说明的保存。 */
class AppReleaseNotesTest {
    @Test
    void longCommitAndSupplementSurviveReleaseStatusUpdates() throws Exception {
        DriverManagerDataSource db =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        String schema = Files.readString(Path.of("../platform-data/src/main/resources/db/install.sql"));
        int begin = schema.indexOf("CREATE TABLE `platform_app_release`");
        new JdbcTemplate(db).execute(schema.substring(begin, schema.indexOf(" ENGINE=", begin)));
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformAppReleaseMapper.xml"));
        PlatformAppReleaseMapper releases =
                new SqlSessionTemplate(factory.getObject()).getMapper(PlatformAppReleaseMapper.class);

        String body = "修复重试\n\n" + "中文正文".repeat(130);
        String supplement = "补".repeat(512);
        PlatformAppRelease release = new PlatformAppRelease();
        release.setAppId("app");
        release.setReleaseNo(1);
        release.setType("NORMAL");
        release.setSnapshotJson("{}");
        release.setStatus("RENDERED");
        release.setCreatedAt(new Date());
        release.setNote(ReleaseNotes.compose(List.of(new CommitMessage("a".repeat(40), body)), supplement, null));
        releases.insert(release);

        release.setStatus("DEPLOYED");
        release.setNote("不应覆盖已保存的发布说明");
        releases.updateById(release);
        PlatformAppRelease stored = releases.selectByNo("app", 1);
        assertThat(stored.getStatus()).isEqualTo("DEPLOYED");
        assertThat(stored.getNote()).isEqualTo("[aaaaaaa] " + body + "\n\n补充说明\n" + supplement);
    }
}
