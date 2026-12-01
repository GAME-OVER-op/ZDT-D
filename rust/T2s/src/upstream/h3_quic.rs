//! Adapt H3 request streams so that finishing one waits for the QUIC ACK.
//! h3-quinn handles the control streams, but its request `finish()` only queues
//! a FIN. T2S closes the one-tunnel connection as soon as both halves finish.

use bytes::{Buf, Bytes};
use h3::{
    error::Code,
    quic::{self, ConnectionErrorIncoming, OpenStreams, RecvStream, SendStream, StreamErrorIncoming, StreamId, WriteBuf},
};
use std::{future::Future, pin::{pin, Pin}, sync::Arc, task::{ready, Context, Poll}};

type BidiResult = Result<(quinn::SendStream, quinn::RecvStream), quinn::ConnectionError>;
type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send>>;

pub(super) struct Connection {
    control: h3_quinn::Connection,
    opener: RequestOpener,
    accept: Option<BoxFuture<BidiResult>>,
}

impl Connection {
    pub(super) fn new(connection: quinn::Connection) -> Self {
        let control = h3_quinn::Connection::new(connection.clone());
        let opener = RequestOpener {
            control: quic::Connection::<Bytes>::opener(&control),
            connection,
            open: None,
        };
        Self { control, opener, accept: None }
    }
}

impl quic::Connection<Bytes> for Connection {
    type RecvStream = h3_quinn::RecvStream;
    type OpenStreams = RequestOpener;

    fn poll_accept_recv(&mut self, cx: &mut Context<'_>) -> Poll<Result<Self::RecvStream, ConnectionErrorIncoming>> {
        quic::Connection::<Bytes>::poll_accept_recv(&mut self.control, cx)
    }

    fn poll_accept_bidi(&mut self, cx: &mut Context<'_>) -> Poll<Result<RequestStream, ConnectionErrorIncoming>> {
        let accept = self.accept.get_or_insert_with(|| {
            let conn = self.opener.connection.clone();
            Box::pin(async move { conn.accept_bi().await })
        });
        let streams = ready!(accept.as_mut().poll(cx));
        self.accept = None;
        Poll::Ready(streams.map(RequestStream::new).map_err(connection_error))
    }

    fn opener(&self) -> RequestOpener {
        RequestOpener {
            control: self.opener.control.clone(),
            connection: self.opener.connection.clone(),
            open: None,
        }
    }
}

impl OpenStreams<Bytes> for Connection {
    type BidiStream = RequestStream;
    type SendStream = h3_quinn::SendStream<Bytes>;

    fn poll_open_bidi(&mut self, cx: &mut Context<'_>) -> Poll<Result<RequestStream, StreamErrorIncoming>> {
        self.opener.poll_open_bidi(cx)
    }

    fn poll_open_send(&mut self, cx: &mut Context<'_>) -> Poll<Result<Self::SendStream, StreamErrorIncoming>> {
        self.opener.poll_open_send(cx)
    }

    fn close(&mut self, code: Code, reason: &[u8]) {
        self.opener.close(code, reason);
    }
}

pub(super) struct RequestOpener {
    control: h3_quinn::OpenStreams,
    connection: quinn::Connection,
    open: Option<BoxFuture<BidiResult>>,
}

impl OpenStreams<Bytes> for RequestOpener {
    type BidiStream = RequestStream;
    type SendStream = h3_quinn::SendStream<Bytes>;

    fn poll_open_bidi(&mut self, cx: &mut Context<'_>) -> Poll<Result<RequestStream, StreamErrorIncoming>> {
        let open = self.open.get_or_insert_with(|| {
            let conn = self.connection.clone();
            Box::pin(async move { conn.open_bi().await })
        });
        let streams = ready!(open.as_mut().poll(cx));
        self.open = None;
        Poll::Ready(streams.map(RequestStream::new).map_err(stream_connection_error))
    }

    fn poll_open_send(&mut self, cx: &mut Context<'_>) -> Poll<Result<Self::SendStream, StreamErrorIncoming>> {
        self.control.poll_open_send(cx)
    }

    fn close(&mut self, code: Code, reason: &[u8]) {
        OpenStreams::<Bytes>::close(&mut self.control, code, reason);
    }
}

pub(super) struct RequestStream {
    send: RequestSend,
    recv: RequestRecv,
}

impl RequestStream {
    fn new((send, recv): (quinn::SendStream, quinn::RecvStream)) -> Self {
        Self { send: RequestSend { stream: send, pending: None, finish: Finish::Open }, recv: RequestRecv(recv) }
    }
}

impl quic::BidiStream<Bytes> for RequestStream {
    type SendStream = RequestSend;
    type RecvStream = RequestRecv;

    fn split(self) -> (RequestSend, RequestRecv) { (self.send, self.recv) }
}

impl SendStream<Bytes> for RequestStream {
    fn poll_ready(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), StreamErrorIncoming>> { self.send.poll_ready(cx) }
    fn send_data<T: Into<WriteBuf<Bytes>>>(&mut self, data: T) -> Result<(), StreamErrorIncoming> { self.send.send_data(data) }
    fn poll_finish(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), StreamErrorIncoming>> { self.send.poll_finish(cx) }
    fn reset(&mut self, code: u64) { self.send.reset(code); }
    fn send_id(&self) -> StreamId { self.send.send_id() }
}

impl RecvStream for RequestStream {
    type Buf = Bytes;
    fn poll_data(&mut self, cx: &mut Context<'_>) -> Poll<Result<Option<Bytes>, StreamErrorIncoming>> { self.recv.poll_data(cx) }
    fn stop_sending(&mut self, code: u64) { self.recv.stop_sending(code); }
    fn recv_id(&self) -> StreamId { self.recv.recv_id() }
}

type StopResult = Result<Option<quinn::VarInt>, quinn::StoppedError>;
enum Finish {
    Open,
    WaitingForAck(BoxFuture<StopResult>),
    Acked,
    Failed,
}

pub(super) struct RequestSend {
    stream: quinn::SendStream,
    pending: Option<WriteBuf<Bytes>>,
    finish: Finish,
}

impl SendStream<Bytes> for RequestSend {
    fn poll_ready(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), StreamErrorIncoming>> {
        if let Some(data) = self.pending.as_mut() {
            while data.has_remaining() {
                let n = ready!(Pin::new(&mut self.stream).poll_write(cx, data.chunk())).map_err(write_error)?;
                data.advance(n);
            }
            self.pending = None;
        }
        Poll::Ready(Ok(()))
    }

    fn send_data<T: Into<WriteBuf<Bytes>>>(&mut self, data: T) -> Result<(), StreamErrorIncoming> {
        if self.pending.is_some() || !matches!(self.finish, Finish::Open) {
            return Err(StreamErrorIncoming::Unknown(Box::new(std::io::Error::other("H3 request stream is not writable"))));
        }
        self.pending = Some(data.into());
        Ok(())
    }

    fn poll_finish(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), StreamErrorIncoming>> {
        if matches!(self.finish, Finish::Failed) {
            return Poll::Ready(Err(StreamErrorIncoming::Unknown(Box::new(std::io::Error::other("H3 request stream was not acknowledged")))));
        }
        if matches!(self.finish, Finish::Open) {
            ready!(self.poll_ready(cx))?;
            self.stream.finish().map_err(|e| StreamErrorIncoming::Unknown(Box::new(e)))?;
            self.finish = Finish::WaitingForAck(Box::pin(self.stream.stopped()));
        }
        if let Finish::WaitingForAck(ack) = &mut self.finish {
            let result = ready!(ack.as_mut().poll(cx));
            self.finish = Finish::Failed;
            match result {
                Ok(None) => self.finish = Finish::Acked,
                Ok(Some(code)) => return Poll::Ready(Err(stream_terminated(code))),
                Err(quinn::StoppedError::ConnectionLost(e)) => return Poll::Ready(Err(stream_connection_error(e))),
                Err(e) => return Poll::Ready(Err(StreamErrorIncoming::Unknown(Box::new(e)))),
            }
        }
        Poll::Ready(Ok(()))
    }

    fn reset(&mut self, code: u64) { let _ = self.stream.reset(quinn::VarInt::from_u64(code).unwrap_or(quinn::VarInt::MAX)); }
    fn send_id(&self) -> StreamId { u64::from(self.stream.id()).try_into().expect("valid QUIC stream ID") }
}

pub(super) struct RequestRecv(quinn::RecvStream);

impl RecvStream for RequestRecv {
    type Buf = Bytes;

    fn poll_data(&mut self, cx: &mut Context<'_>) -> Poll<Result<Option<Bytes>, StreamErrorIncoming>> {
        // read_chunk is cancel-safe; Quinn keeps the waker on the stream.
        let chunk = ready!(pin!(self.0.read_chunk(super::TUNNEL_BUFFER_BYTES, true)).poll(cx)).map_err(read_error)?;
        Poll::Ready(Ok(chunk.map(|chunk| chunk.bytes)))
    }

    fn stop_sending(&mut self, code: u64) { let _ = self.0.stop(quinn::VarInt::from_u64(code).unwrap_or(quinn::VarInt::MAX)); }
    fn recv_id(&self) -> StreamId { u64::from(self.0.id()).try_into().expect("valid QUIC stream ID") }
}

fn connection_error(error: quinn::ConnectionError) -> ConnectionErrorIncoming {
    match error {
        quinn::ConnectionError::ApplicationClosed(close) => ConnectionErrorIncoming::ApplicationClose { error_code: close.error_code.into() },
        quinn::ConnectionError::TimedOut => ConnectionErrorIncoming::Timeout,
        other => ConnectionErrorIncoming::Undefined(Arc::new(other)),
    }
}

fn stream_connection_error(error: quinn::ConnectionError) -> StreamErrorIncoming {
    StreamErrorIncoming::ConnectionErrorIncoming { connection_error: connection_error(error) }
}

fn stream_terminated(code: quinn::VarInt) -> StreamErrorIncoming {
    StreamErrorIncoming::StreamTerminated { error_code: code.into_inner() }
}

fn write_error(error: quinn::WriteError) -> StreamErrorIncoming {
    match error {
        quinn::WriteError::Stopped(code) => stream_terminated(code),
        quinn::WriteError::ConnectionLost(e) => stream_connection_error(e),
        other => StreamErrorIncoming::Unknown(Box::new(other)),
    }
}

fn read_error(error: quinn::ReadError) -> StreamErrorIncoming {
    match error {
        quinn::ReadError::Reset(code) => stream_terminated(code),
        quinn::ReadError::ConnectionLost(e) => stream_connection_error(e),
        other => StreamErrorIncoming::Unknown(Box::new(other)),
    }
}
