use serde::Deserialize;
use std::{
    collections::HashMap,
    path::{Path, PathBuf},
};

const ICON_SIDE: i32 = 48;
const ICON_CHANNELS: i32 = 4;
#[cfg(test)]
use std::time::Duration;

#[async_trait::async_trait]
pub trait Sink: Send {
    async fn send(
        &mut self,
        notification: &Notification,
        previous: Option<u32>,
    ) -> anyhow::Result<u32>;
    async fn dismiss(&mut self, id: u32) -> anyhow::Result<()>;
}

pub struct DesktopSink;
#[async_trait::async_trait]
impl Sink for DesktopSink {
    async fn send(&mut self, n: &Notification, previous: Option<u32>) -> anyhow::Result<u32> {
        use zbus::zvariant::{Structure, Value};
        let app = n.app_icon.as_deref().and_then(decode_icon);
        let large = n.large_icon.as_deref().and_then(decode_icon);
        let mut hints = HashMap::from([("urgency", Value::from(n.urgency))]);
        if let Some(pixels) = large.filter(|pixels| app.as_ref() != Some(pixels)) {
            let image = Structure::from((
                ICON_SIDE,
                ICON_SIDE,
                ICON_SIDE * ICON_CHANNELS,
                true,
                8_i32,
                ICON_CHANNELS,
                pixels,
            ));
            hints.insert("image-data", Value::from(image));
        }
        let app_uri = if let Some(pixels) = app {
            tokio::task::spawn_blocking(move || cached_icon_uri(&icon_cache_dir()?, &pixels).ok())
                .await
                .ok()
                .flatten()
        } else {
            None
        };
        let icon = app_uri.as_deref().unwrap_or("dialog-information");
        let bus = zbus::Connection::session().await?;
        let proxy = notifications_proxy(&bus).await?;
        let actions: Vec<&str> = Vec::new();
        Ok(proxy
            .call(
                "Notify",
                &(
                    n.app_name.as_str(),
                    previous.unwrap_or_default(),
                    icon,
                    n.title.as_str(),
                    n.message.as_str(),
                    actions,
                    hints,
                    n.timeout_ms.max(-1),
                ),
            )
            .await?)
    }
    async fn dismiss(&mut self, id: u32) -> anyhow::Result<()> {
        let bus = zbus::Connection::session().await?;
        let proxy = notifications_proxy(&bus).await?;
        proxy.call::<_, _, ()>("CloseNotification", &(id,)).await?;
        Ok(())
    }
}

pub(crate) async fn notifications_proxy(bus: &zbus::Connection) -> zbus::Result<zbus::Proxy<'_>> {
    zbus::Proxy::new(
        bus,
        "org.freedesktop.Notifications",
        "/org/freedesktop/Notifications",
        "org.freedesktop.Notifications",
    )
    .await
}

#[derive(Deserialize)]
pub struct Notification {
    pub(crate) key: String,
    app_name: String,
    title: String,
    message: String,
    pub(crate) urgency: u8,
    timeout_ms: i32,
    #[serde(rename = "icon_rgba")]
    app_icon: Option<String>,
    large_icon: Option<String>,
}
fn decode_icon(encoded: &str) -> Option<Vec<u8>> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    const BYTES: usize = (ICON_SIDE * ICON_SIDE * ICON_CHANNELS) as usize;
    if encoded.len() != BYTES / 3 * 4 {
        return None;
    }
    let pixels = STANDARD.decode(encoded).ok()?;
    if pixels.len() != BYTES {
        return None;
    }
    Some(pixels)
}

fn icon_cache_dir() -> Option<PathBuf> {
    let base = std::env::var_os("XDG_CACHE_HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
        .or_else(|| {
            std::env::var_os("HOME")
                .map(PathBuf::from)
                .filter(|path| path.is_absolute())
                .map(|path| path.join(".cache"))
        })?;
    Some(base.join("localbell/icons"))
}

fn cached_icon_uri(dir: &Path, pixels: &[u8]) -> anyhow::Result<String> {
    use percent_encoding::{NON_ALPHANUMERIC, percent_encode};
    use sha2::{Digest, Sha256};
    const PATH_BYTES: &percent_encoding::AsciiSet = &NON_ALPHANUMERIC
        .remove(b'/')
        .remove(b'-')
        .remove(b'_')
        .remove(b'.')
        .remove(b'~');
    let path = dir.join(format!("{:x}.png", Sha256::digest(pixels)));
    if !path.is_file() {
        std::fs::create_dir_all(dir)?;
        let mut file = tempfile::NamedTempFile::new_in(dir)?;
        let mut encoder = png::Encoder::new(file.as_file_mut(), ICON_SIDE as u32, ICON_SIDE as u32);
        encoder.set_color(png::ColorType::Rgba);
        encoder.set_depth(png::BitDepth::Eight);
        let mut writer = encoder.write_header()?;
        writer.write_image_data(pixels)?;
        writer.finish()?;
        file.persist(path.as_path())?;
    }
    Ok(format!(
        "file://{}",
        percent_encode(path.as_os_str().as_encoded_bytes(), PATH_BYTES)
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn accepts_only_bounded_rgba_app_artwork() {
        use base64::{Engine, engine::general_purpose::STANDARD};
        let valid = STANDARD.encode(vec![0_u8; 48 * 48 * 4]);
        assert!(decode_icon(&valid).is_some());
        assert!(decode_icon("").is_none());
        assert!(decode_icon(&"*".repeat(valid.len())).is_none());
        assert!(decode_icon(&(valid + "AAAA")).is_none());
    }

    #[test]
    fn caches_rgba_as_an_escaped_file_uri() -> anyhow::Result<()> {
        let root = tempfile::tempdir()?;
        let dir = root.path().join("space #");
        let pixels = [0, 127, 255, 128].repeat(48 * 48);
        let uri = cached_icon_uri(&dir, &pixels)?;
        assert!(uri.starts_with("file:///"));
        assert!(uri.contains("space%20%23/"));
        assert_eq!(uri, cached_icon_uri(&dir, &pixels)?);
        let path = std::fs::read_dir(&dir)?.next().unwrap()?.path();
        assert_eq!(std::fs::read_dir(&dir)?.count(), 1);
        let mut reader =
            png::Decoder::new(std::io::BufReader::new(std::fs::File::open(path)?)).read_info()?;
        let mut decoded = vec![0; reader.output_buffer_size().unwrap()];
        let info = reader.next_frame(&mut decoded)?;
        assert_eq!(
            (info.width, info.height, info.color_type),
            (48, 48, png::ColorType::Rgba)
        );
        assert_eq!(pixels, decoded);
        Ok(())
    }

    #[test]
    fn legacy_desktop_payload_accepts_the_new_field() -> anyhow::Result<()> {
        #[derive(Deserialize)]
        struct LegacyArtwork {
            icon_rgba: Option<String>,
        }
        let old = json!({"key":"sample", "app_name":"Fixture", "title":"Title", "message":"Text", "urgency":1, "timeout_ms":-1, "icon_rgba":"identity"});
        let legacy: Notification = serde_json::from_value(old.clone())?;
        assert_eq!(legacy.app_icon.as_deref(), Some("identity"));
        assert!(legacy.large_icon.is_none());
        let mut new = old;
        new["large_icon"] = json!("context");
        let legacy: LegacyArtwork = serde_json::from_value(new.clone())?;
        assert_eq!(legacy.icon_rgba.as_deref(), Some("identity"));
        assert_eq!(
            serde_json::from_value::<Notification>(new)?
                .large_icon
                .as_deref(),
            Some("context")
        );
        Ok(())
    }

    struct TestNotifications;

    #[zbus::interface(name = "org.freedesktop.Notifications")]
    impl TestNotifications {
        #[allow(clippy::too_many_arguments)] // Standard D-Bus Notify signature.
        fn notify(
            &self,
            app: &str,
            previous: u32,
            icon: &str,
            title: &str,
            body: &str,
            actions: Vec<String>,
            hints: std::collections::HashMap<String, zbus::zvariant::OwnedValue>,
            timeout: i32,
        ) -> zbus::fdo::Result<u32> {
            let _ = (app, body, actions);
            if title == "LocalBell test notification"
                && (timeout != -1
                    || hints
                        .get("urgency")
                        .and_then(|value| u8::try_from(value).ok())
                        != Some(1))
            {
                return Err(zbus::fdo::Error::Failed(
                    "Unexpected urgency or expiration".into(),
                ));
            }
            let expects_image =
                previous == 42 || matches!(title, "Dual artwork fixture" | "Context only");
            let expects_icon = (expects_image && title != "Context only")
                || title == "LocalBell test notification"
                || title == "Identity only";
            assert_eq!(icon.starts_with("file:///"), expects_icon);
            assert_eq!(expects_image, hints.contains_key("image-data"));
            if let Some(image) = hints.get("image-data") {
                type ImageData = (i32, i32, i32, bool, i32, i32, Vec<u8>);
                let image = ImageData::try_from(image.try_clone().unwrap()).unwrap();
                assert_eq!(
                    image,
                    (48, 48, 192, true, 8, 4, [0, 255, 0, 128].repeat(48 * 48))
                );
            }
            Ok(42)
        }

        fn close_notification(&self, id: u32) -> zbus::fdo::Result<()> {
            if id == 42 {
                Ok(())
            } else {
                Err(zbus::fdo::Error::Failed("Unexpected ID".into()))
            }
        }
    }

    #[tokio::test]
    async fn desktop_delivery_recovers_on_a_private_bus() -> anyhow::Result<()> {
        if std::env::var_os("LOCALBELL_PRIVATE_DBUS_TEST").is_none() {
            // The fixture is started only by the explicit private-bus command.
            return Ok(());
        }
        anyhow::ensure!(
            std::env::var_os("DBUS_SESSION_BUS_ADDRESS").is_some(),
            "Private D-Bus address is required"
        );
        let mut notification = Notification {
            key: "fixture".into(),
            app_name: "LocalBell".into(),
            title: "Test".into(),
            message: "Fixture only".into(),
            urgency: 1,
            timeout_ms: 500,
            app_icon: None,
            large_icon: None,
        };
        let mut sink = DesktopSink;
        tokio::time::timeout(Duration::from_secs(3), async {
            assert!(sink.send(&notification, None).await.is_err());
            let _bus = zbus::connection::Builder::session()?
                .name("org.freedesktop.Notifications")?
                .serve_at("/org/freedesktop/Notifications", TestNotifications)?
                .build()
                .await?;
            assert_eq!(sink.send(&notification, None).await?, 42);
            use base64::{Engine, engine::general_purpose::STANDARD};
            notification.app_icon = Some(STANDARD.encode([255, 0, 0, 255].repeat(48 * 48)));
            notification.large_icon = Some(STANDARD.encode([0, 255, 0, 128].repeat(48 * 48)));
            assert_eq!(sink.send(&notification, Some(42)).await?, 42);
            let good_large = notification.large_icon.take().unwrap();
            notification.title = "Identity only".into();
            notification.large_icon = notification.app_icon.clone();
            assert_eq!(sink.send(&notification, None).await?, 42);
            notification.large_icon = Some("invalid".into());
            assert_eq!(sink.send(&notification, None).await?, 42);
            notification.title = "Context only".into();
            notification.app_icon = Some("invalid".into());
            notification.large_icon = Some(good_large);
            assert_eq!(sink.send(&notification, None).await?, 42);
            sink.dismiss(42).await?;
            use localbell::session_client::Event;
            let mut delivered = HashMap::new();
            let payload = json!({"key":"session-fixture", "app_name":"LocalBell", "title":"Test",
                "message":"Fixture only", "urgency":1, "timeout_ms":500});
            assert!(crate::phone::deliver(&mut delivered, Event::Notification(payload)).await?);
            assert!(
                crate::phone::deliver(&mut delivered, Event::Dismiss("session-fixture".into()))
                    .await?
            );
            assert!(delivered.is_empty());
            Ok::<(), anyhow::Error>(())
        })
        .await??;
        Ok(())
    }

    #[tokio::test]
    async fn emulator_reverse_session_delivers_test_notification() -> anyhow::Result<()> {
        use localbell::{
            session_client::{self, Event},
            session_tls,
        };
        let Some(port) = std::env::var("LOCALBELL_EMULATOR_PORT").ok() else {
            return Ok(());
        };
        anyhow::ensure!(
            std::env::var_os("LOCALBELL_PRIVATE_DBUS_TEST").is_some(),
            "Run on an isolated D-Bus session"
        );
        let address = std::net::SocketAddrV4::new(std::net::Ipv4Addr::LOCALHOST, port.parse()?);
        let _bus = zbus::connection::Builder::session()?
            .name("org.freedesktop.Notifications")?
            .serve_at("/org/freedesktop/Notifications", TestNotifications)?
            .build()
            .await?;
        tokio::time::timeout(Duration::from_secs(50), async {
            let (mut socket, leaf) = loop {
                match session_tls::enroll(address).await {
                    Ok(connection) => break connection,
                    Err(_) => tokio::time::sleep(Duration::from_millis(250)).await,
                }
            };
            let mut saved = None;
            session_client::pair(&mut socket, leaf, |number| assert_eq!(number.len(), 6), || async { tokio::time::sleep(Duration::from_secs(6)).await; true }, |credential| {
                saved = Some(credential.clone());
                Ok(())
            }).await?;
            drop(socket);
            let saved = saved.ok_or_else(|| anyhow::anyhow!("Fixture did not save a credential"))?;
            // Leave the authenticated connection open but withhold its first pong.
            let mut silent = session_tls::connect(address, saved.leaf).await?;
            use localbell::session_frame;
            let auth = serde_json::json!({"v": 1, "type": "authenticate", "token": hex::encode(saved.token)});
            session_frame::write(&mut silent, &serde_json::to_vec(&auth)?).await?;
            let reply = session_frame::read(&mut silent).await?.ok_or_else(|| anyhow::anyhow!("Missing authentication reply"))?;
            assert_eq!(serde_json::from_slice::<serde_json::Value>(&reply)?["type"], "authenticated");
            session_frame::write(&mut silent, br#"{"v":1,"type":"readiness","ready":true}"#).await?;
            let ping = session_frame::read(&mut silent).await?.ok_or_else(|| anyhow::anyhow!("Missing ping"))?;
            assert_eq!(serde_json::from_slice::<serde_json::Value>(&ping)?, serde_json::json!({"v":1,"type":"ping"}));
            let closed = tokio::time::timeout(Duration::from_secs(5), session_frame::read(&mut silent)).await?;
            assert!(matches!(closed, Ok(None)) || closed.is_err_and(|err| err.kind() == std::io::ErrorKind::UnexpectedEof));
            tokio::time::sleep(Duration::from_secs(2)).await;

            let mut socket = session_tls::connect(address, saved.leaf).await?;
            let (tx, rx) = tokio::sync::oneshot::channel();
            let mut tx = Some(tx);
            let mut delivered = HashMap::new();
            let mut latest = None;
            let session = session_client::forward_with_status(&mut socket, &saved, true, || (), |sample| latest = Some(sample), |event| {
                let response = tx.take();
                let mut active = std::mem::take(&mut delivered);
                async move {
                    let expected = matches!(&event, Event::Notification(value) if (value["title"] == "LocalBell test notification" || value["title"] == "Dual artwork fixture") && value["icon_rgba"].is_string());
                    let accepted = expected && crate::phone::deliver(&mut active, event).await.unwrap_or(false);
                    if let Some(response) = response { let _ = response.send(accepted); }
                    accepted
                }
            });
            // The Android UI verifies the acknowledged result before closing the session.
            let (result, accepted) = tokio::join!(session, rx);
            if let Err(error) = result {
                // Stopping the foreground service may close the connection without close_notify.
                if !error.downcast_ref::<std::io::Error>().is_some_and(|io| io.kind() == std::io::ErrorKind::UnexpectedEof) {
                    return Err(error);
                }
            }
            anyhow::ensure!(accepted?, "The isolated daemon did not receive test artwork");
            assert!(latest.is_some_and(|sample| sample.count >= 1));
            Ok::<(), anyhow::Error>(())
        }).await??;
        Ok(())
    }
}
