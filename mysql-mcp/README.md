# Local MySQL MCP

独立 Java stdio MCP server，用于让 Claude Code 通过受限工具执行 MySQL SQL。

## Build

```bash
mvn package
```

生成文件：

```text
target/mysql-mcp-1.0.0.jar
```

## Required environment variables

```bash
export MYSQL_MCP_JDBC_URL='jdbc:mysql://127.0.0.1:3306/app?useSSL=false&serverTimezone=Asia/Shanghai'
export MYSQL_MCP_USER='mysql_user'
export MYSQL_MCP_PASSWORD='password'
```

表和操作权限由 MySQL 数据库账号及 JDBC URL 中选择的库控制。

可选：

```bash
export MYSQL_MCP_MAX_ROWS='100'
export MYSQL_MCP_QUERY_TIMEOUT_SECONDS='5'
```

## Claude Code MCP config example

```json
{
  "mcpServers": {
    "mysql-local": {
      "command": "java",
      "args": ["-jar", "D:/software/project/mysql-mcp/target/mysql-mcp-1.0.0.jar"],
      "env": {
        "MYSQL_MCP_JDBC_URL": "jdbc:mysql://127.0.0.1:3306/app?useSSL=false&serverTimezone=Asia/Shanghai",
        "MYSQL_MCP_USER": "mysql_user",
        "MYSQL_MCP_PASSWORD": "password",
        "MYSQL_MCP_MAX_ROWS": "100",
        "MYSQL_MCP_QUERY_TIMEOUT_SECONDS": "5"
      }
    }
  }
}
```

## Tools

- `mysql_connect`: 测试当前配置的 MySQL 连接，并返回数据库、驱动和用户等元信息。
- `mysql_execute`: 执行单条 MySQL SQL，支持 `SELECT`、`INSERT`、`UPDATE`、`DELETE`、`CREATE`、`ALTER`、`DROP` 等；拒绝多语句，结果集会强制 `LIMIT`。
- `mysql_list_tables`: 连接数据库并列出当前账号在当前库中可见的表和视图。
- `mysql_describe_table`: 查看指定表的字段、类型、是否可空、默认值、自增和主键信息。

推荐使用顺序：

1. 调用 `mysql_connect` 验证数据库连接。
2. 调用 `mysql_list_tables` 查看可访问表和视图。
3. 调用 `mysql_describe_table` 查看目标表结构。
4. 调用 `mysql_execute` 执行查询、插入、更新或删除。

## Safety notes

- 使用最小权限数据库账号，只授予当前库和当前任务需要的操作权限。
- 通过 JDBC URL 连接到目标库，表访问范围由数据库账号权限控制。
- 不连接生产主库，优先连接开发库或测试库。
- 谨慎执行 `UPDATE`、`DELETE`、`DROP`、`ALTER` 等写操作或 DDL。
- 不要允许包含密码、token、secret、credential、private_key 等敏感字段的查询结果；列名过滤不能替代数据库权限控制。
- 该 MCP 使用 stdio，不监听端口。
