//! 本机局域网 IPv4 探测（管理台向用户展示这台电脑的 IP）。
//!
//! 手机在同一 Wi-Fi 下连本机服务（OpenAI 兼容端口 / 电脑备份）时需要知道电脑的 IP；
//! 管理台其余位置遵守不展示接口地址与路径的口径，这里只补这一项用户视角的连接信息。
//!
//! 边界：优先用 UDP connect 向公网地址做内核路由查表选出源地址，**不发送任何数据包**、
//! 不联网、不占端口；无默认路由（纯离线局域网）时退回解析本机主机名。两者都拿不到时返回
//! `None`，前端显示未检测到局域网地址，不影响服务启动。

use std::net::{IpAddr, Ipv4Addr, ToSocketAddrs, UdpSocket};

/// 只展示可用于局域网直连的 IPv4：排除回环、未指定、链路本地（169.254）与组播地址。
fn is_usable_ipv4(ip: Ipv4Addr) -> bool {
    !ip.is_loopback()
        && !ip.is_unspecified()
        && !ip.is_link_local()
        && !ip.is_broadcast()
        && !ip.is_multicast()
}

/// 私有网段优先于公网地址：多网卡机器（Wi-Fi + 以太网 + 虚拟网卡）时更可能选中手机能连的那块。
fn is_private_ipv4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 10 || (o[0] == 172 && (16..=31).contains(&o[1])) || (o[0] == 192 && o[1] == 168)
}

/// 从候选地址里挑一个最合适的：有效 IPv4 优先、私有网段优先，其余保持发现顺序。
fn pick_best(candidates: impl IntoIterator<Item = IpAddr>) -> Option<String> {
    let mut usable: Vec<Ipv4Addr> = candidates
        .into_iter()
        .filter_map(|addr| match addr {
            IpAddr::V4(v4) if is_usable_ipv4(v4) => Some(v4),
            _ => None,
        })
        .collect();
    usable.sort_by_key(|ip| !is_private_ipv4(*ip));
    usable.first().map(|ip| ip.to_string())
}

/// 返回最适合给手机在同一 Wi-Fi 下连接的本机 IPv4 地址；无可用地址时返回 `None`。
pub fn primary_local_ipv4() -> Option<String> {
    // ---- 路由查表：UDP connect 不发包，只让内核按路由表确定出接口源地址 ----
    if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
        if sock.connect("8.8.8.8:80").is_ok() {
            if let Ok(addr) = sock.local_addr() {
                if let Some(ip) = pick_best([addr.ip()]) {
                    return Some(ip);
                }
            }
        }
    }

    // ---- 离线兜底：解析本机主机名（Windows 取 COMPUTERNAME，Unix 取 HOSTNAME）----
    let hostname = std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_default();
    if !hostname.is_empty() {
        if let Ok(addrs) = (hostname.as_str(), 0).to_socket_addrs() {
            if let Some(ip) = pick_best(addrs.map(|a| a.ip())) {
                return Some(ip);
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn 只挑可用且私有优先的_ipv4() {
        let picked = pick_best([
            "127.0.0.1".parse().unwrap(),
            "169.254.1.2".parse().unwrap(),
            "203.0.113.8".parse().unwrap(),
            "192.168.1.23".parse().unwrap(),
        ]);
        assert_eq!(picked.as_deref(), Some("192.168.1.23"));
        assert_eq!(pick_best(["127.0.0.1".parse().unwrap()]), None);
    }

    #[test]
    fn 探测结果要么是合法可用_ipv4_要么为空() {
        if let Some(ip) = primary_local_ipv4() {
            let v4: Ipv4Addr = ip.parse().expect("应返回 IPv4 字符串");
            assert!(is_usable_ipv4(v4));
        }
    }
}
