package com.gt.kb.govern;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.kb.govern.SensitiveRules.Rule;
import com.gt.kb.model.BlockMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensitiveMaskTest {

    @TempDir
    Path tempDir;

    private static final List<Rule> DEFAULTS = SensitiveRules.defaults();

    @Test
    @DisplayName("分组引用留住上下文：网段还在，主机位没了")
    void groupReferencesKeepContext() {
        assertEquals("主库 192.168.*.*，从库 10.*.*.*。",
                SensitiveMask.mask("主库 192.168.1.10，从库 10.20.30.40。", DEFAULTS));
        assertEquals("password=***", SensitiveMask.mask("password=Sup3rSecret", DEFAULTS));
        assertEquals("138****5678", SensitiveMask.mask("13812345678", DEFAULTS));
    }

    @Test
    @DisplayName("打码是幂等的：盖过一次的文本再盖一遍不会越改越花")
    void maskingIsIdempotent() {
        String once = SensitiveMask.mask("192.168.1.10 上 password=abc123，联系 13812345678", DEFAULTS);
        assertEquals(once, SensitiveMask.mask(once, DEFAULTS));
    }

    @Test
    @DisplayName("没命中的正文逐字保留，打码不是整段替换")
    void untouchedTextIsPreserved() {
        String text = "# 索引\n\n给查询字段建索引，注意选择性。\n";
        assertEquals(text, SensitiveMask.mask(text, DEFAULTS));
        assertEquals("", SensitiveMask.mask("", DEFAULTS));
        assertEquals(null, SensitiveMask.mask(null, DEFAULTS));
        assertEquals("原文", SensitiveMask.mask("原文", List.of()));
    }

    @Test
    @DisplayName("手写 yaml 里的 $ 引用写错时退回字面量，不能把整段正文吞掉")
    void badMaskTemplateFallsBackToLiteral() {
        Rule bad = new Rule("坏模板", Pattern.compile("password=(\\S+)"), BlockMeta.SENS_HIGH, "$9=***");
        String out = SensitiveMask.mask("前文 password=abc123 后文", List.of(bad));

        assertEquals("前文 *** 后文", out);
        assertFalse(out.contains("abc123"));
    }

    @Test
    @DisplayName("AI 出口统一入口：配置关掉就原样返回，开着就按进程级规则打码")
    void forAiHonoursConfigSwitch() {
        SensitiveRules.bind(tempDir);
        AppConfig cfg = AppConfig.getInstance();
        boolean before = cfg.getBoolean(ConfigKeys.KB_AI_MASK_MEDIUM);
        try {
            cfg.set(ConfigKeys.KB_AI_MASK_MEDIUM, "true");
            assertEquals("password=***", SensitiveMask.forAi("password=abc123"));

            cfg.set(ConfigKeys.KB_AI_MASK_MEDIUM, "false");
            assertEquals("password=abc123", SensitiveMask.forAi("password=abc123"));
        } finally {
            cfg.set(ConfigKeys.KB_AI_MASK_MEDIUM, String.valueOf(before));
        }
    }

    @Test
    @DisplayName("规则文件缺失时 AI 出口仍按内置规则打码，不会因为没配置就漏明文")
    void forAiStillMasksWithoutRulesFile() {
        SensitiveRules.bind(tempDir);
        assertTrue(SensitiveMask.forAi("口令：abc123").contains("***"));
    }

    // ==================== 生产笔记里实际出现、但第一版规则盖不住的写法 ====================

    @Test
    @DisplayName("下划线前缀的环境变量：POSTGRES_PASSWORD= 也要打掉")
    void underscorePrefixedEnvVarIsMasked() {
        String out = SensitiveMask.mask("-e POSTGRES_PASSWORD=Sup3rSecret -e POSTGRES_USER=redash", DEFAULTS);

        assertFalse(out.contains("Sup3rSecret"), out);
        assertTrue(out.contains("POSTGRES_PASSWORD=***"), out);
        assertTrue(out.contains("POSTGRES_USER=redash"), "用户名不是口令，不该被顺手打掉: " + out);
    }

    @Test
    @DisplayName("键带引号、等号两边有空格：TOML/JSON 风格的 \"password\" = 也要打掉")
    void quotedKeyWithSpacesIsMasked() {
        String out = SensitiveMask.mask("\"password\" = \"Sup3rSecret\",", DEFAULTS);

        assertFalse(out.contains("Sup3rSecret"), out);
        assertTrue(out.contains("password"), out);
        assertTrue(out.contains("***"), out);
    }

    @Test
    @DisplayName("中文标签不带冒号：「密码 xxx」「密码是xxx」是配置笔记里最常见的写法")
    void chineseLabelWithoutColonIsMasked() {
        assertEquals("密码=***", SensitiveMask.mask("密码 Sup3rSecret", DEFAULTS));
        assertEquals("密码=***", SensitiveMask.mask("密码是Sup3rSecret", DEFAULTS));
        assertEquals("主机 10.*.*.*\n密码=***", SensitiveMask.mask("主机 10.20.30.40\n密码  Sup3rSecret", DEFAULTS));
    }

    @Test
    @DisplayName("中文叙述不被当成口令：「密码 修改为…」这类句子一个字都不该动")
    void chineseNarrativeIsNotMasked() {
        for (String text : new String[] {
                "密码 修改为新的值", "口令 长度至少八位", "密码 强度要求见下", "密钥 由运维统一保管"}) {
            assertEquals(text, SensitiveMask.mask(text, DEFAULTS), text);
        }
    }

    @Test
    @DisplayName("命令行与 SQL 里的口令：--password xxx、IDENTIFIED BY 'xxx'")
    void cliAndSqlCredentialsAreMasked() {
        String cli = SensitiveMask.mask("superset reset-password --username admin --password 123456", DEFAULTS);
        assertFalse(cli.contains("123456"), cli);
        assertTrue(cli.contains("--username admin"), "用户名该留着，它是排查线索: " + cli);

        String sql = SensitiveMask.mask("CREATE USER 'superset'@'%' IDENTIFIED BY 'Sup3rSecret';", DEFAULTS);
        assertFalse(sql.contains("Sup3rSecret"), sql);
        assertTrue(sql.contains("CREATE USER 'superset'@'%'"), sql);

        assertEquals(cli, SensitiveMask.mask(cli, DEFAULTS), "打码要幂等");
        assertEquals(sql, SensitiveMask.mask(sql, DEFAULTS), "打码要幂等");
    }

    @Test
    @DisplayName("地址紧跟在参数后面：mysql -h10.0.0.1 里的内网地址也要打掉")
    void ipGluedToCliFlagIsMasked() {
        assertEquals("mysql -h10.*.*.* -P9030 -uroot",
                SensitiveMask.mask("mysql -h10.20.30.40 -P9030 -uroot", DEFAULTS));
    }

    @Test
    @DisplayName("更长的点分串不被撕开：1.10.0.0.1 不是内网地址，原样保留")
    void longerDottedStringIsNotTornApart() {
        String text = "版本号 1.10.0.0.1 与 2192.168.1.1 都不是内网地址";
        assertEquals(text, SensitiveMask.mask(text, DEFAULTS));
    }

    // ==================== 跨行误报：生产笔记里逐条命中核对出来的 ====================

    @Test
    @DisplayName("叙述句尾的标签不吞下一行命令：生成密钥/修改密码/# 默认密码 都不是口令赋值")
    void narrativeLabelDoesNotSwallowNextLineCommand() {
        for (String text : new String[] {
                "生成密钥\nssh-keygen -t rsa -b 4096",
                "安装公钥私钥\nssh-keygen -t ed25519",
                "      # 默认密码\n    command: redis-server --appendonly yes",
                "修改用户密码\nrabbitmq-plugins enable rabbitmq_management",
                "将在控制台上打印密码\ndocker logs jenkins",
                "修改安装完的密码\nmysql -uroot -p",
                "… 替换为你的地图 API 密钥\napi-key = your-key"}) {
            assertEquals(text, SensitiveMask.mask(text, DEFAULTS), text);
        }
    }

    @Test
    @DisplayName("分隔线与三字母散文词不是口令：「密码 ----」「密码 abc」原样保留")
    void punctuationRunAndShortWordAreNotCredentials() {
        assertEquals("密码 ----", SensitiveMask.mask("密码 ----", DEFAULTS));
        assertEquals("密码 abc", SensitiveMask.mask("密码 abc", DEFAULTS));
        assertEquals("数据中台密码\n---- 分隔线 ----",
                SensitiveMask.mask("数据中台密码\n---- 分隔线 ----", DEFAULTS));
    }

    @Test
    @DisplayName("标签独占一行、下一行就是凭据本身：这种跨行是真口令，仍要打掉且保住换行")
    void credentialAloneOnNextLineIsStillMasked() {
        assertEquals("密钥\n***",
                SensitiveMask.mask("密钥\nsk-9f8a7b6c5d4e3f2a1b0c9d8e7f6a5b4c", DEFAULTS));
        assertEquals("惠拍密码\n***", SensitiveMask.mask("惠拍密码\nabcde123456", DEFAULTS));
        assertEquals("登录密码\n    ***", SensitiveMask.mask("登录密码\n    Abcd1234efgh", DEFAULTS));
    }

    @Test
    @DisplayName("跨行真口令打码后幂等，且不会把下一行的命令顺手吃掉")
    void crossLineMaskingIsIdempotentAndKeepsTheRest() {
        String once = SensitiveMask.mask("密钥\nsk-9f8a7b6c5d4e3f2a1b0c9d8e7f6a5b4c\n上面这串别外传", DEFAULTS);

        assertEquals("密钥\n***\n上面这串别外传", once);
        assertEquals(once, SensitiveMask.mask(once, DEFAULTS));
    }

    @Test
    @DisplayName("退化值不是凭据：中英对照的破折号、占位横线、格言体「投资密码」都不该判 high")
    void degenerateValuesAreNotCredentials() {
        for (String text : new String[] {
                "New password: - 新密码",
                "Re-enter new password: - 再次输入密码",
                "账号密码：-------",
                "投资密码: 行情总在绝望中诞生，在半信半疑中成长",
                "密码：",
                "password=",
                "IDENTIFIED BY ''",
                "--password ---"}) {
            assertEquals(text, SensitiveMask.mask(text, DEFAULTS), text);
        }
    }

    @Test
    @DisplayName("加了值形状门槛后，真凭据一个都不许漏：短口令、纯数字、带引号照打")
    void realCredentialsStillMaskedAfterValueShapeGuard() {
        assertEquals("密码=***", SensitiveMask.mask("密码：abc", DEFAULTS));
        assertEquals("密码=***", SensitiveMask.mask("密码：123456", DEFAULTS));
        assertEquals("password=***", SensitiveMask.mask("password=x", DEFAULTS));
        assertFalse(SensitiveMask.mask("mongodb://u:Ab1@10.20.30.40:27017", DEFAULTS).contains("Ab1"));
        assertFalse(SensitiveMask.mask("IDENTIFIED BY 'a1'", DEFAULTS).contains("'a1'"));
    }

    @Test
    @DisplayName("mysql 客户端 -p 紧贴口令要打掉：长选项规则盖不住这种写法")
    void mysqlGluedPasswordIsMasked() {
        assertEquals("mysql -h10.*.*.* -uroot -p***",
                SensitiveMask.mask("mysql -h10.20.30.40 -uroot -pSandboxPass123", DEFAULTS));
        assertEquals("mysqldump -uroot -p*** db > f.sql",
                SensitiveMask.mask("mysqldump -uroot -pAbc12345 db > f.sql", DEFAULTS));
        assertEquals("mysql -uroot -p***", SensitiveMask.mask("mysql -uroot -p123456", DEFAULTS));
        assertEquals("MYSQL -uroot -p***", SensitiveMask.mask("MYSQL -uroot -pAbc12345", DEFAULTS));
        assertFalse(SensitiveMask.mask("mysql -uroot -p'Abc12345'", DEFAULTS).contains("Abc12345"));
    }

    @Test
    @DisplayName("-p 在别处是端口不是口令：docker 映射、redis 端口、mysql 大写 -P 都不许误判")
    void portFlagsAreNotCredentials() {
        for (String text : new String[] {
                "docker run -p3306:3306 mysql:8",
                "docker run -p 3306:3306 mysql:8",
                "docker run -p3306 mysql:8",
                "docker run --name mysql -p 8080:8080 nginx",
                "redis-cli -h 127.0.0.1 -p 6379",
                "mysql -h127.0.0.1 -P3306 -uroot",
                "mysql -P 3306 -uroot",
                "psql -h 127.0.0.1 -p 5432 -U postgres"}) {
            assertEquals(text, SensitiveMask.mask(text, DEFAULTS), text);
        }
    }

    @Test
    @DisplayName("mysql -p 不带值或带空格都不是口令：交互输入与库名不能被打掉")
    void bareOrSpacedMysqlPasswordFlagIsNotMasked() {
        for (String text : new String[] {
                "mysql -uroot -p",
                "mysql -uroot -p ",
                "mysql -p mydb",
                "mysql -uroot -p mydb",
                "mysql -p --database=mydb",
                "mysql -uroot -p\n输入口令后回车"}) {
            assertEquals(text, SensitiveMask.mask(text, DEFAULTS), text);
        }
    }

    @Test
    @DisplayName("mysql 口令打码幂等，且不吃掉同一行后面的库名与重定向")
    void mysqlMaskingIsIdempotentAndKeepsTheRest() {
        String once = SensitiveMask.mask("mysqldump -uroot -pAbc12345 mydb > /tmp/mydb.sql", DEFAULTS);
        assertEquals("mysqldump -uroot -p*** mydb > /tmp/mydb.sql", once);
        assertEquals(once, SensitiveMask.mask(once, DEFAULTS));
    }
}