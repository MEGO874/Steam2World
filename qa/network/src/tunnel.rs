//! Two userspace WireGuard peers. There are no device drivers, OS routes or external endpoints.
use boringtun::{
    noise::{Tunn, TunnResult},
    x25519::{PublicKey, StaticSecret},
};
use etherparse::{PacketBuilder, UdpSlice};
use rand_core::OsRng;
use std::{
    io,
    net::{Ipv4Addr, UdpSocket},
    time::Duration,
};

const LOCAL: Ipv4Addr = Ipv4Addr::LOCALHOST;
const MAX: usize = 4096;

pub struct Link {
    edge: Tunn,
    gateway: Tunn,
    a: UdpSocket,
    b: UdpSocket,
}

fn udp(from: &UdpSocket, to: &UdpSocket, bytes: &[u8]) -> io::Result<Vec<u8>> {
    if from.send(bytes)? != bytes.len() {
        return Err(io::Error::other("short datagram"));
    }
    let mut packet = [0u8; MAX];
    let n = to.recv(&mut packet)?;
    Ok(packet[..n].to_vec())
}

fn network(result: TunnResult<'_>) -> io::Result<&[u8]> {
    match result {
        TunnResult::WriteToNetwork(bytes) => Ok(bytes),
        _ => Err(io::Error::other("WireGuard did not emit a datagram")),
    }
}

impl Link {
    pub fn new() -> io::Result<Self> {
        let a = UdpSocket::bind((LOCAL, 0))?;
        let b = UdpSocket::bind((LOCAL, 0))?;
        for (from, to) in [(&a, &b), (&b, &a)] {
            from.connect(to.local_addr()?)?;
            from.set_read_timeout(Some(Duration::from_secs(1)))?;
        }
        let secret_a = StaticSecret::random_from_rng(OsRng);
        let secret_b = StaticSecret::random_from_rng(OsRng);
        let public_a = PublicKey::from(&secret_a);
        let public_b = PublicKey::from(&secret_b);
        let mut edge = Tunn::new(secret_a, public_b, None, None, 1, None);
        let mut gateway = Tunn::new(secret_b, public_a, None, None, 2, None);
        let mut buf = [0u8; MAX];
        let hello = udp(
            &a,
            &b,
            network(edge.format_handshake_initiation(&mut buf, false))?,
        )?;
        let reply = udp(
            &b,
            &a,
            network(gateway.decapsulate(None, &hello, &mut buf))?,
        )?;
        let ack = udp(&a, &b, network(edge.decapsulate(None, &reply, &mut buf))?)?;
        if !matches!(gateway.decapsulate(None, &ack, &mut buf), TunnResult::Done) {
            return Err(io::Error::other("WireGuard handshake failed"));
        }
        Ok(Self {
            edge,
            gateway,
            a,
            b,
        })
    }

    pub fn carry(&mut self, payload: &[u8], outbound: bool) -> io::Result<Vec<u8>> {
        if payload.len() > MAX - 128 {
            return Err(io::Error::other("oversize inner datagram"));
        }
        let (source, sink, a, b, src, dst) = if outbound {
            (&mut self.edge, &mut self.gateway, &self.a, &self.b, 1, 2)
        } else {
            (&mut self.gateway, &mut self.edge, &self.b, &self.a, 2, 1)
        };
        let builder = PacketBuilder::ipv4([192, 0, 2, src], [192, 0, 2, dst], 64).udp(31111, 31112);
        let mut inner = Vec::with_capacity(builder.size(payload.len()));
        builder
            .write(&mut inner, payload)
            .map_err(io::Error::other)?;
        let mut buf = [0u8; MAX];
        let wire = udp(a, b, network(source.encapsulate(&inner, &mut buf))?)?;
        let decoded = match sink.decapsulate(None, &wire, &mut buf) {
            TunnResult::WriteToTunnelV4(packet, _) => packet,
            _ => return Err(io::Error::other("unexpected tunnel result")),
        };
        if decoded != inner {
            return Err(io::Error::other("tunnel changed the IP packet"));
        }
        let datagram = UdpSlice::from_slice(&decoded[20..]).map_err(io::Error::other)?;
        Ok(datagram.payload().to_vec())
    }
}

#[test]
fn two_way_data() {
    let mut link = Link::new().unwrap();
    for n in [1, 32, 512, 1280, 1450] {
        let bytes = vec![17; n];
        for outbound in [true, false] {
            assert_eq!(link.carry(&bytes, outbound).unwrap(), bytes);
        }
    }
}
