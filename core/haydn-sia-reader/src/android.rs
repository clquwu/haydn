//! What `SiaNative.kt` calls. It blocks until the file is there, so never from the main thread.

use crate::{read, Error, Limits, Result};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::OnceLock;
use std::time::Duration;

fn runtime() -> &'static tokio::runtime::Runtime {
    static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().expect("threads can be started")
    })
}

impl From<jni::errors::Error> for Error {
    fn from(_: jni::errors::Error) -> Self {
        Error::Other("Android didn't take the answer")
    }
}

#[no_mangle]
extern "system" fn Java_chat_haydn_shared_SiaNative_read(
    mut env: JNIEnv,
    _: JClass,
    ticket: JString,
    sha256: JString,
    max_bytes: jint,
    limit_ms: jlong,
    own_network: jboolean,
) -> jbyteArray {
    let work = |env: &mut JNIEnv| -> Result<jbyteArray> {
        let (ticket, sha256): (String, String) = (env.get_string(&ticket)?.into(), env.get_string(&sha256)?.into());
        let limits = Limits {
            bytes: max_bytes.max(0) as u64,
            time: Duration::from_millis(limit_ms.max(0) as u64),
            own_network: own_network != 0,
        };
        let data = runtime().block_on(read(&ticket, &sha256, &limits))?;
        let given: JByteArray = env.byte_array_from_slice(&data)?;
        Ok(given.into_raw())
    };
    let why = match catch_unwind(AssertUnwindSafe(|| work(&mut env))) {
        Ok(Ok(data)) => return data,
        Ok(Err(error)) => error.to_string(),
        Err(_) => "Reading from Sia stopped unexpectedly".to_string(),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/io/IOException", why);
    }
    std::ptr::null_mut()
}
