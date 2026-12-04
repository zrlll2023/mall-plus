# ---------- Build Stage ----------
FROM maven:3.9.9-eclipse-temurin-17 AS builder
WORKDIR /build

# 先拷贝 pom.xml 利用 Docker 层缓存下载依赖
COPY pom.xml .
RUN mvn -B -q dependency:go-offline || true

# 拷贝源码并打包（跳过依赖外部数据库的集成测试）
COPY src ./src
RUN mvn -B clean package -DskipTests

# ---------- Runtime Stage ----------
FROM eclipse-temurin:17-jre
WORKDIR /app

ENV TZ=Asia/Shanghai
ENV JAVA_OPTS="-Xms512m -Xmx1024m"

COPY --from=builder /build/target/*.jar app.jar
RUN mkdir -p /app/uploads

EXPOSE 8080

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
