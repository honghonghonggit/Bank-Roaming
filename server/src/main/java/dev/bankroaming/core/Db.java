package dev.bankroaming.core;

import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** 서버와 시뮬레이터가 같은 코드를 쓰도록 스프링 컨테이너 없이도 만들 수 있게 한 DB 접근 도우미. */
public final class Db {
    public final JdbcClient sql;
    private final TransactionTemplate tx;

    public Db(DataSource ds, String schemaFile) {
        new ResourceDatabasePopulator(new ClassPathResource(schemaFile)).execute(ds);
        sql = JdbcClient.create(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    }

    public <T> T tx(Supplier<T> work) { return tx.execute(s -> work.get()); }
    public void run(Runnable work) { tx.executeWithoutResult(s -> work.run()); }

    public long num(String q, Object... args) {
        return sql.sql(q).params(args).query(Long.class).single();
    }
}
