import pytest

from emu.avd import (
    AndroidAvdHomeDoesNotExist,
    AvdWriter,
    SystemImageDownloadFailed,
    UnsupportedAbiOrCpu,
)


@pytest.mark.test_infra
def test_throw_on_unknown_avd_root(pytestconfig):
    with pytest.raises(AndroidAvdHomeDoesNotExist):
        AvdWriter(avd_home="/bar/foo/guusku", fetcher=pytestconfig.getoption("fetcher"))


@pytest.mark.test_infra
def test_throw_on_unknown_cpu(pytestconfig, tmp_path):
    writer = AvdWriter(avd_home=tmp_path, fetcher=pytestconfig.getoption("fetcher"))
    with pytest.raises(UnsupportedAbiOrCpu):
        writer.create(abi="BADCPU", api="33", tag="google_apis")


@pytest.mark.test_infra
def test_throw_on_unknown_tag(pytestconfig, tmp_path):
    writer = AvdWriter(avd_home=tmp_path, fetcher=pytestconfig.getoption("fetcher"))
    with pytest.raises(SystemImageDownloadFailed):
        writer.create(abi="arm64-v8a", api="33", tag="wanou?")


@pytest.mark.test_infra
def test_can_write_avd(pytestconfig, tmp_path):
    writer = AvdWriter(avd_home=tmp_path, fetcher=pytestconfig.getoption("fetcher"))
    cfg = writer.create(abi="arm64-v8a", api="33", tag="google_apis")

    assert cfg.name == "33_google_apis_arm64-v8a_Pixel2"
    assert cfg.avd_ini.exists()
    assert (cfg.directory / "config.ini").exists()


def _create_avd_with_custom_image(avd_home, config):
    # A custom image.sysdir.1 skips the system image lookup, so the fetcher is never run.
    writer = AvdWriter(avd_home=avd_home, fetcher=avd_home / "unused_fetcher")
    return writer.create_from_config(
        {"abi": "x86_64", "image.sysdir.1": str(avd_home / "sysimg"), **config}
    )


@pytest.mark.test_infra
def test_writes_device_environment_ini(tmp_path):
    cfg = _create_avd_with_custom_image(
        tmp_path, {"api": "36", "tag.id": "ai-glasses", "device.name": "AIG"}
    )

    env_ini = cfg.directory / "environment.ini"
    assert env_ini.read_text(encoding="utf-8").strip() == "scene.mode = image360"


@pytest.mark.test_infra
def test_no_environment_ini_without_device_template(tmp_path):
    cfg = _create_avd_with_custom_image(tmp_path, {"api": "33", "tag.id": "google_apis"})

    assert (cfg.directory / "config.ini").exists()
    assert not (cfg.directory / "environment.ini").exists()
