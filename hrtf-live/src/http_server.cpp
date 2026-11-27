#include "http_server.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cstring>
#include <thread>

namespace {

std::string urlDecode(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        if (s[i] == '+') {
            out.push_back(' ');
        } else if (s[i] == '%' && i + 2 < s.size()) {
            auto hex = [](char c) -> int {
                if (c >= '0' && c <= '9') return c - '0';
                if (c >= 'a' && c <= 'f') return c - 'a' + 10;
                if (c >= 'A' && c <= 'F') return c - 'A' + 10;
                return -1;
            };
            const int h = hex(s[i + 1]), l = hex(s[i + 2]);
            if (h >= 0 && l >= 0) {
                out.push_back(static_cast<char>((h << 4) | l));
                i += 2;
            } else {
                out.push_back(s[i]);
            }
        } else {
            out.push_back(s[i]);
        }
    }
    return out;
}

void parseQuery(const std::string& raw, std::map<std::string, std::string>& out) {
    size_t start = 0;
    while (start < raw.size()) {
        const size_t amp = raw.find('&', start);
        const std::string kv =
            raw.substr(start, amp == std::string::npos ? std::string::npos
                                                       : amp - start);
        const size_t eq = kv.find('=');
        if (eq != std::string::npos) {
            out[urlDecode(kv.substr(0, eq))] = urlDecode(kv.substr(eq + 1));
        }
        if (amp == std::string::npos) break;
        start = amp + 1;
    }
}

bool sendAll(int fd, const std::string& data) {
    size_t off = 0;
    while (off < data.size()) {
        const ssize_t n = send(fd, data.data() + off, data.size() - off, 0);
        if (n <= 0) return false;
        off += static_cast<size_t>(n);
    }
    return true;
}

}  // namespace

HttpServer::HttpServer(int preferredPort, HttpHandler handler)
    : preferredPort_(preferredPort), handler_(std::move(handler)) {}

HttpServer::~HttpServer() {
    if (fd_ >= 0) close(fd_);
}

bool HttpServer::listenOn(int& actualPort) {
    for (int attempt = 0; attempt < 10; ++attempt) {
        const int port = preferredPort_ + attempt;
        const int fd = socket(AF_INET, SOCK_STREAM, 0);
        if (fd < 0) return false;
        int reuse = 1;
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));

        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_port = htons(static_cast<uint16_t>(port));
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);  // 只监听 127.0.0.1
        if (bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
            close(fd);
            continue;
        }
        if (listen(fd, 16) != 0) {
            close(fd);
            continue;
        }
        fd_ = fd;
        actualPort = port;
        return true;
    }
    return false;
}

void HttpServer::serve() {
    while (!quit_.load()) {
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(fd_, &rfds);
        timeval tv{1, 0};
        const int r = select(fd_ + 1, &rfds, nullptr, nullptr, &tv);
        if (r <= 0) continue;
        const int client = accept(fd_, nullptr, nullptr);
        if (client < 0) continue;
        std::thread([this, client]() {
            handleConnection(client);
            close(client);
        }).detach();
    }
}

void HttpServer::handleConnection(int client) {
    char buf[8192] = {};
    const ssize_t n = recv(client, buf, sizeof(buf) - 1, 0);
    if (n <= 0) return;
    buf[n] = '\0';

    // 解析请求行：METHOD PATH?QUERY HTTP/x.y
    std::string line(buf, static_cast<size_t>(n));
    const size_t nl = line.find('\n');
    if (nl != std::string::npos) line.resize(nl);
    size_t sp1 = line.find(' ');
    if (sp1 == std::string::npos) return;
    size_t sp2 = line.find(' ', sp1 + 1);
    if (sp2 == std::string::npos) return;

    HttpRequest req;
    req.method = line.substr(0, sp1);
    const std::string target = line.substr(sp1 + 1, sp2 - sp1 - 1);
    const size_t q = target.find('?');
    req.path = urlDecode(target.substr(0, q));
    if (q != std::string::npos) {
        req.rawQuery = target.substr(q + 1);
        parseQuery(req.rawQuery, req.query);
    }

    HttpResponse res = handler_(req);
    const char* statusText = (res.status == 200) ? "OK" :
                             (res.status == 404) ? "Not Found" : "Error";
    std::string header =
        "HTTP/1.1 " + std::to_string(res.status) + " " + statusText + "\r\n" +
        "Content-Type: " + res.contentType + "\r\n" +
        "Content-Length: " + std::to_string(res.body.size()) + "\r\n" +
        "Cache-Control: no-store\r\n" +
        "Connection: close\r\n\r\n";
    sendAll(client, header);
    sendAll(client, res.body);
}
