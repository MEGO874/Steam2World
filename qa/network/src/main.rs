//! Test-only, bounded, single-peer UDP path. No socket ever binds outside 127.0.0.1.
mod edge;
mod tunnel;

use edge::{Edge, Nat};
use std::{
    cmp::Reverse,
    collections::BinaryHeap,
    env,
    io::{self, Write},
    net::{Ipv4Addr, SocketAddr, UdpSocket},
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

#[derive(Default)]
struct Metrics {
    passed: u32,
    discarded: u32,
    duplicated: u32,
    delayed: u32,
}

#[derive(PartialEq, Eq, Ord, PartialOrd)]
struct Pending {
    due: Instant,
    to_host: bool,
    data: Vec<u8>,
}

const LOCAL: Ipv4Addr = Ipv4Addr::LOCALHOST;

fn main() -> io::Result<()> {
    let args: Vec<_> = env::args().collect();
    if args.len() != 7 {
        return Err(io::Error::other(
            "case, four binary flags and local test port required",
        ));
    }
    let case = args[1].as_str();
    let flags = &args[2..6];
    assert!(flags.iter().all(|s| s == "1" || s == "0"));
    let enabled = |n: usize| flags[n] == "1";
    let destination: u16 = args[6].parse().map_err(io::Error::other)?;
    if destination < 1024 {
        return Err(io::Error::other(
            "only a local ephemeral test port is allowed",
        ));
    }
    let nat = match case {
        "restricted" => Nat::PortRestricted,
        "symmetric" => Nat::Symmetric,
        "double" => Nat::Double,
        "standard" | "no-host-egress" | "no-client-egress" | "switch" | "loss" | "flap" | "lag"
        | "mtu" | "cut" | "closed" => Nat::Open,
        _ => return Err(io::Error::other("unknown test case")),
    };
    let mut host = Edge::new(enabled(0), enabled(2), nat, case == "no-host-egress")?;
    let mut guest = Edge::new(enabled(1), enabled(3), nat, case == "no-client-egress")?;
    let front = UdpSocket::bind((LOCAL, 0))?;
    let back = UdpSocket::bind((LOCAL, 0))?;
    let target = SocketAddr::from((LOCAL, destination));
    let mut client = None;
    front.set_nonblocking(true)?;
    back.set_nonblocking(true)?;
    let (tx, rx) = mpsc::channel();
    thread::spawn(move || {
        let _ = io::stdin().read_line(&mut String::new());
        let _ = tx.send(());
    });
    println!("READY {}", front.local_addr()?.port());
    io::stdout().flush()?;
    let mut stats = Metrics::default();
    let mut count = 0u32;
    let mut queued = BinaryHeap::<Reverse<Pending>>::new();
    let mut packet = [0u8; 4096];
    let mut flap_end = None;
    let end = Instant::now() + Duration::from_secs(60);
    while Instant::now() < end && rx.try_recv().is_err() {
        let mut active = false;
        for (socket, to_host) in [(&front, true), (&back, false)] {
            for _ in 0..64 {
                let (n, src) = match socket.recv_from(&mut packet) {
                    Ok(received) => received,
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                    Err(e) if e.kind() == io::ErrorKind::ConnectionReset => break,
                    Err(e) => return Err(e),
                };
                if src.ip() != LOCAL || n == 0 || n > 3900 {
                    continue;
                }
                if to_host {
                    if src != *client.get_or_insert(src) {
                        continue;
                    }
                } else if src != target || client.is_none() {
                    continue;
                }
                count += 1;
                active = true;
                if count == 14 {
                    match case {
                        "switch" => {
                            guest.rotate(true)?;
                            host.rotate(true)?;
                        }
                        "flap" => flap_end = Some(Instant::now() + Duration::from_millis(750)),
                        "double" | "symmetric" | "restricted" => {
                            guest.rotate(false)?;
                            host.rotate(false)?;
                        }
                        _ => {}
                    }
                }
                let (outbound, inbound) = if to_host {
                    (&mut guest, &mut host)
                } else {
                    (&mut host, &mut guest)
                };
                let Some(bytes) = outbound.transfer(true, packet[..n].to_vec())? else {
                    continue;
                };
                if case == "closed"
                    || case == "cut" && count >= 14
                    || case == "loss" && count.is_multiple_of(23)
                    || case == "mtu" && n > 1252
                    || flap_end.is_some_and(|t| Instant::now() < t)
                {
                    stats.discarded += 1;
                    continue;
                }
                let Some(data) = inbound.transfer(false, bytes)? else {
                    continue;
                };
                let delay = match case {
                    "lag" => 45 + (count * 31 % 40),
                    "loss" if count.is_multiple_of(7) => 16,
                    _ => 0,
                };
                if delay != 0 {
                    stats.delayed += 1;
                }
                let due = Instant::now() + Duration::from_millis(delay as u64);
                if queued.len() > 4096 {
                    return Err(io::Error::other("path backlog"));
                }
                if case == "loss" && count.is_multiple_of(29) {
                    stats.duplicated += 1;
                    queued.push(Reverse(Pending {
                        due: due + Duration::from_millis(4),
                        to_host,
                        data: data.clone(),
                    }));
                }
                queued.push(Reverse(Pending { due, to_host, data }));
            }
        }
        while queued
            .peek()
            .is_some_and(|next| next.0.due <= Instant::now())
        {
            let Reverse(item) = queued.pop().unwrap();
            if item.to_host {
                back.send_to(&item.data, target)?;
            } else {
                front.send_to(&item.data, client.unwrap())?;
            }
            stats.passed += 1;
        }
        if !active {
            thread::sleep(Duration::from_millis(1));
        }
    }
    println!(
        "COUNTS {} {} {} {} {} {} {} {} {} {} {}",
        stats.passed,
        stats.discarded,
        stats.duplicated,
        stats.delayed,
        host.tunnel_packets,
        guest.tunnel_packets,
        host.filtered,
        guest.filtered,
        host.blocked,
        guest.blocked,
        host.remapped + guest.remapped
    );
    Ok(())
}
