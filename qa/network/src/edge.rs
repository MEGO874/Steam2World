//! Two independently configured test edges and a fixed relay, all on loopback.
//! Each translation uses a distinct local UDP source port. No system firewall changes.
use crate::tunnel::Link;
use std::{
    io,
    net::{Ipv4Addr, SocketAddr, UdpSocket},
    time::Duration,
};

#[derive(Clone, Copy, Default, PartialEq, Eq)]
pub enum Nat {
    #[default]
    Open,
    PortRestricted,
    Symmetric,
    Double,
}

fn bind() -> io::Result<UdpSocket> {
    let socket = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0))?;
    socket.set_read_timeout(Some(Duration::from_secs(1)))?;
    Ok(socket)
}

// A single, synchronous hop. Never accept an address or destination from the network.
fn hop(source: &UdpSocket, sink: &UdpSocket, packet: &[u8]) -> io::Result<(SocketAddr, Vec<u8>)> {
    let mut bytes = [0u8; 4096];
    source.send_to(packet, sink.local_addr()?)?;
    let (n, sender) = sink.recv_from(&mut bytes)?;
    if sender != source.local_addr()? || &bytes[..n] != packet {
        return Err(io::Error::other("unexpected loopback datagram"));
    }
    Ok((sender, bytes[..n].to_vec()))
}

struct Mapping {
    inside: UdpSocket,
    first: Option<UdpSocket>,
    outside: UdpSocket,
    alternative: Option<UdpSocket>,
    allowed: Option<SocketAddr>,
}

impl Mapping {
    fn new(kind: Nat) -> io::Result<Self> {
        Ok(Self {
            inside: bind()?,
            first: (kind == Nat::Double).then(bind).transpose()?,
            outside: bind()?,
            alternative: (kind == Nat::Symmetric).then(bind).transpose()?,
            allowed: None,
        })
    }

    fn outbound(&mut self, relay: &UdpSocket, packet: &[u8]) -> io::Result<Vec<u8>> {
        let target = relay.local_addr()?;
        let mut origin = &self.inside;
        let mut data = packet.to_vec();
        if let Some(first) = &self.first {
            data = hop(origin, first, &data)?.1;
            origin = first;
        }
        let public = match (self.allowed, self.alternative.as_ref()) {
            (Some(bound), Some(other)) if bound != target => other,
            _ => &self.outside,
        };
        data = hop(origin, public, &data)?.1;
        let (observed, data) = hop(public, relay, &data)?;
        if observed == self.inside.local_addr()? {
            return Err(io::Error::other("source port was not translated"));
        }
        self.allowed.get_or_insert(target);
        Ok(data)
    }
}

pub struct Edge {
    relay: UdpSocket,
    nat: Nat,
    filter: bool,
    outgoing_blocked: bool,
    mapping: Mapping,
    link: Option<Link>,
    pub filtered: u32,
    pub tunnel_packets: u32,
    pub blocked: u32,
    pub remapped: u32,
}

impl Edge {
    pub fn new(vpn: bool, filter: bool, nat: Nat, blocked: bool) -> io::Result<Self> {
        let mut edge = Self {
            relay: bind()?,
            filter,
            nat,
            outgoing_blocked: blocked,
            mapping: Mapping::new(nat)?,
            link: vpn.then(Link::new).transpose()?,
            filtered: 0,
            tunnel_packets: 0,
            blocked: 0,
            remapped: 0,
        };
        let unrelated = bind()?;
        // Send an actual unsolicited datagram before and after the outbound relay registration.
        let open = !filter && nat == Nat::Open;
        assert_eq!(edge.inbound(Some(&unrelated), b"before")?.is_some(), open);
        edge.register()?;
        if !blocked {
            assert_eq!(edge.inbound(Some(&unrelated), b"after")?.is_some(), open);
        }
        Ok(edge)
    }

    fn register(&mut self) -> io::Result<()> {
        // Models SDR: each peer initiates its own association. Valve's router is not contacted here.
        if self.outgoing_blocked {
            return Ok(());
        }
        self.mapping.outbound(&self.relay, b"register")?;
        if self.inbound(None, b"reply")?.is_none() {
            return Err(io::Error::other("registered relay blocked"));
        }
        Ok(())
    }

    pub fn rotate(&mut self, toggle_vpn: bool) -> io::Result<()> {
        self.remapped += 1;
        self.mapping = Mapping::new(self.nat)?;
        if toggle_vpn {
            self.link = if self.link.is_some() {
                None
            } else {
                Some(Link::new()?)
            };
        }
        self.register()
    }

    fn inbound(
        &mut self,
        source: Option<&UdpSocket>,
        packet: &[u8],
    ) -> io::Result<Option<Vec<u8>>> {
        let (from, mut data) = hop(source.unwrap_or(&self.relay), &self.mapping.outside, packet)?;
        if self.mapping.allowed != Some(from) {
            if self.filter {
                self.filtered += 1;
                return Ok(None);
            }
            if self.nat != Nat::Open {
                return Ok(None);
            }
        }
        let mut origin = &self.mapping.outside;
        if let Some(first) = &self.mapping.first {
            data = hop(origin, first, &data)?.1;
            origin = first;
        }
        Ok(Some(hop(origin, &self.mapping.inside, &data)?.1))
    }

    pub fn transfer(&mut self, outbound: bool, mut data: Vec<u8>) -> io::Result<Option<Vec<u8>>> {
        if outbound && self.outgoing_blocked {
            self.blocked += 1;
            return Ok(None);
        }
        if !outbound {
            let Some(filtered) = self.inbound(None, &data)? else {
                self.blocked += 1;
                return Ok(None);
            };
            data = filtered;
        }
        if let Some(link) = self.link.as_mut() {
            data = link.carry(&data, outbound)?;
            self.tunnel_packets += 1;
        }
        if outbound {
            data = self.mapping.outbound(&self.relay, &data)?;
        }
        Ok(Some(data))
    }
}

#[test]
fn filters_and_translated_ports() {
    for nat in [Nat::Open, Nat::PortRestricted, Nat::Symmetric, Nat::Double] {
        for filter in [false, true] {
            let mut edge = Edge::new(false, filter, nat, false).unwrap();
            let port = edge.mapping.outside.local_addr().unwrap();
            assert!(edge.transfer(true, vec![1, 2, 3]).unwrap().is_some());
            assert!(edge.transfer(false, vec![4, 5, 6]).unwrap().is_some());
            let secondary = bind().unwrap();
            edge.mapping
                .outbound(&secondary, b"other-destination")
                .unwrap();
            if nat == Nat::Symmetric {
                assert_ne!(
                    port,
                    edge.mapping
                        .alternative
                        .as_ref()
                        .unwrap()
                        .local_addr()
                        .unwrap()
                );
            }
            assert_eq!(
                edge.inbound(Some(&secondary), b"unsolicited")
                    .unwrap()
                    .is_some(),
                !filter && nat == Nat::Open
            );
            edge.rotate(false).unwrap();
            assert_ne!(port, edge.mapping.outside.local_addr().unwrap());
            assert!(edge.inbound(None, b"rebound").unwrap().is_some());
            let mut blocked = Edge::new(false, filter, nat, true).unwrap();
            assert!(blocked.transfer(true, vec![1]).unwrap().is_none());
        }
    }
}
