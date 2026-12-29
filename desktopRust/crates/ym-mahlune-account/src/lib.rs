//! The app's own username / password account for ymix voting (Mahlune's `:mahlune-account`): the
//! service client, the signed-in state, the form rules and the slider-captcha protocol.

mod accounts;
mod api;
mod password_hash;
pub mod rules;

pub use accounts::{
    ACCOUNT_KEY, INSTALL_ID_KEY, TOKEN_KEY, MahluneAccountState, MahluneAccounts, capture_unless_environmental,
};
pub use api::{
    CaptchaAnswer, CaptchaChallenge, HttpMahluneAccountApi, KNOWN_REASONS, REFUSAL_PREFIX, SignUpResult,
    SignedInSession, TrackPoint, MahluneAccount, MahluneAccountApi, MahluneAccountError, MahluneAccountRefusal,
    MahluneAccountResult, MahluneDevice,
};
