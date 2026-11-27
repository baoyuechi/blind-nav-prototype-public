#pragma once

#include <atomic>
#include <functional>
#include <map>
#include <string>

struct HttpRequest {
    std::string method;
    std::string path;
    std::string rawQuery;
    std::map<std::string, std::string> query;
};

struct HttpResponse {
    int status = 200;
    std::string contentType = "application/json; charset=utf-8";
    std::string body;
};

using HttpHandler = std::function<HttpResponse(const HttpRequest&)>;

/**
 * 极简本地 HTTP 服务，只绑定 127.0.0.1，无第三方依赖。
 * 只处理 GET + query，用于浏览器 GUI 与实时音频进程之间传参数。
 */
class HttpServer {
public:
    HttpServer(int preferredPort, HttpHandler handler);
    ~HttpServer();

    /** 绑定端口；若被占用则 +1 重试。actualPort 返回实际端口。 */
    bool listenOn(int& actualPort);
    /** accept 循环；requestStop() 后最多 1 秒返回。 */
    void serve();
    void requestStop() { quit_.store(true); }
    int fd() const { return fd_; }

private:
    void handleConnection(int client);

    int preferredPort_ = 0;
    int fd_ = -1;
    HttpHandler handler_;
    std::atomic<bool> quit_{false};
};
