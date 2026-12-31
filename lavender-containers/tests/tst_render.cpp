#include "ContainersController.h"
#include "FakeDaemon.h"
#include "Register.h"

#include <QDir>
#include <QGuiApplication>
#include <QPalette>
#include <QFile>
#include <QImage>
#include <QQmlComponent>
#include <QQmlEngine>
#include <QQuickItem>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QTest>
#include <cmath>
#include <functional>

// Pixels, not properties. Each control is drawn offscreen under whatever style QT_QUICK_CONTROLS_STYLE names, the window is grabbed,
// and the pixels where a label's text sits must contrast with the panel behind them. ctest runs this once per style.
class TestRender : public QObject
{
    Q_OBJECT
private:
    static bool waitFor(const std::function<bool()> &condition)
    {
        for (int i = 0; i < 100 && !condition(); ++i) QTest::qWait(50);
        return condition();
    }

    static double luminance(const QColor &c)
    {
        auto channel = [](double v) { return v <= 0.03928 ? v / 12.92 : std::pow((v + 0.055) / 1.055, 2.4); };
        return 0.2126 * channel(c.redF()) + 0.7152 * channel(c.greenF()) + 0.0722 * channel(c.blueF());
    }
    static double contrast(const QColor &a, const QColor &b)
    {
        double hi = luminance(a), lo = luminance(b);
        if (hi < lo) std::swap(hi, lo);
        return (hi + 0.05) / (lo + 0.05);
    }

    static QQuickItem *create(QQmlEngine &engine, const QByteArray &source, const QVariantMap &properties = {})
    {
        QQmlComponent component(&engine);
        component.setData(source, QUrl(QStringLiteral("qrc:/lavender-test/render.qml")));
        for (int i = 0; i < 100 && component.isLoading(); ++i) QTest::qWait(10);
        QObject *object = component.isError() ? nullptr : component.createWithInitialProperties(properties);
        if (!object) qWarning().noquote() << component.errorString();
        return qobject_cast<QQuickItem *>(object);
    }

    static void host(QQuickWindow &window, QQuickItem *item, QSizeF size)
    {
        window.resize(size.toSize());
        item->setParentItem(window.contentItem());
        item->setSize(size);
        window.show();
        QVERIFY(QTest::qWaitForWindowExposed(&window));
        QTest::qWait(150);
    }

    static QList<QQuickItem *> all(QQuickItem *root, const QString &objectName)
    {
        QList<QQuickItem *> found;
        for (QQuickItem *child : root->childItems()) {
            if (child->objectName() == objectName) found << child;
            found += all(child, objectName);
        }
        return found;
    }

    // The best contrast against `panel` among the pixels inside `rect`: where text is, some pixel is close to the text colour.
    static double bestContrast(const QImage &image, QRectF rect, const QColor &panel)
    {
        const QRect area = rect.toAlignedRect().intersected(image.rect());
        double best = 0;
        for (int y = area.top(); y <= area.bottom(); ++y) {
            for (int x = area.left(); x <= area.right(); ++x) {
                best = std::max(best, contrast(image.pixelColor(x, y), panel));
            }
        }
        return best;
    }

    // Every Text that is drawn on a panel of ours: the pixels of its box must contain text a person can read.
    static QStringList unreadable(QQuickWindow &window, QQuickItem *root, int *checked)
    {
        QStringList failures;
        const QImage image = window.grabWindow();
        static const char *own[] = {"QQuickTextField", "QQuickTextArea", "QQuickComboBox", "QQuickButton", "QQuickItemDelegate", "QQuickTabButton"};
        std::function<void(QQuickItem *)> walk = [&](QQuickItem *item) {
            if (item->inherits("QQuickText") && item->isVisible() && !item->property("text").toString().isEmpty()) {
                bool skip = false;
                QQuickItem *panelItem = nullptr;
                for (QQuickItem *up = item->parentItem(); up; up = up->parentItem()) {
                    for (const char *name : own) skip = skip || up->inherits(name);
                    if (!panelItem && up->inherits("QQuickRectangle") && up->property("color").value<QColor>().alpha() == 255) panelItem = up;
                }
                const double contentWidth = item->property("contentWidth").toDouble();
                const double contentHeight = item->property("contentHeight").toDouble();
                if (!skip && panelItem && contentWidth > 0) {
                    ++*checked;
                    // Only where the text itself is drawn: a CheckBox's label item also spans the (light) indicator, as its left padding.
                    const double left = item->property("leftPadding").toDouble(), right = item->property("rightPadding").toDouble();
                    const double top = item->property("topPadding").toDouble();
                    const QRectF box = item->mapRectToScene(QRectF(left, top, std::max(1.0, std::min(item->width() - left - right, contentWidth)), std::min(item->height(), contentHeight)));
                    const QColor panel = panelItem->property("color").value<QColor>();
                    const double ratio = bestContrast(image, box, panel);
                    if (ratio < 4.5) {
                        failures << QStringLiteral("\"%1\": the best pixel contrast is %2:1 on %3").arg(item->property("text").toString().left(40)).arg(ratio, 0, 'f', 2).arg(panel.name());
                    }
                }
            }
            for (QQuickItem *child : item->childItems()) walk(child);
        };
        walk(root);
        return failures;
    }

private Q_SLOTS:
    void initTestCase()
    {
        // QQuickStyle::availableStyles() needs Qt 6.5; look for the style's folder on the import path instead.
        QQmlEngine probe;
        const QString name = QQuickStyle::name();
        bool installed = false;
        for (const QString &path : probe.importPathList()) {
            installed = installed || QDir(path + QStringLiteral("/QtQuick/Controls/") + name).exists() || QFile::exists(QString(path + QLatin1Char('/') + name).replace(QLatin1Char('.'), QLatin1Char('/')) + QStringLiteral("/qmldir"));
        }
        if (!installed) {
            QSKIP(qPrintable(QStringLiteral("The style '%1' is not installed here").arg(name)));
        }
        LavenderContainers::registerTypes();
        qInfo().noquote() << "Rendering under the style" << QQuickStyle::name();
    }

    void aCheckBoxLabelIsDrawnInTheTextColourWhateverTheStyle()
    {
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = create(engine, "import QtQuick\nimport QtQuick.Controls\nimport Lavender.Containers 1.0\nimport com.oniimediaworks.rainbow.ui as RUi\n"
                                    "Rectangle { color: LavenderPalette.surface; Column { spacing: 8; padding: 8;"
                                    " RUi.CheckBox { objectName: \"on\"; text: \"Play the guest's sound on this desktop\"; checked: true }"
                                    " RUi.CheckBox { objectName: \"off\"; text: \"Advanced\" }"
                                    " RUi.CheckBox { objectName: \"disabled\"; text: \"Not offered\"; enabled: false } } }");
        QVERIFY(view);
        host(window, view, QSizeF(420, 160));
        int checked = 0;
        const QStringList failures = unreadable(window, view, &checked);
        QCOMPARE(checked, 3);
        QVERIFY2(failures.isEmpty(), qPrintable(failures.join(QLatin1Char('\n'))));
        delete view;
    }

    void theCheckerSeesDarkTextOnADarkPanelInTheBasicStyle()
    {
        if (QQuickStyle::name() != QLatin1String("Basic")) QSKIP("The stock label colour is only known for the Basic style");
        QQuickWindow window;
        QQmlEngine engine;
        auto *bad = create(engine, "import QtQuick\nimport QtQuick.Controls\nimport Lavender.Containers 1.0\n"
                                   "Rectangle { color: \"#1F1C36\"; Column { padding: 8; CheckBox { text: \"Advanced\" } } }");
        QVERIFY(bad);
        host(window, bad, QSizeF(300, 80));
        int checked = 0;
        QVERIFY(!unreadable(window, bad, &checked).isEmpty());
        QCOMPARE(checked, 1);
        delete bad;
    }

    // The surfaces follow the system color scheme, so every label must stay readable under Breeze Light (the platform
    // default here) and Breeze Dark, whose role values are in docs/ENVIRONMENT-MANAGER-UI-REFERENCES.md.
    void everyLabelOfTheFormsAndTheListIsReadableInThePixels_data()
    {
        QTest::addColumn<bool>("dark");
        QTest::newRow("light") << false;
        QTest::newRow("dark") << true;
    }

    void everyLabelOfTheFormsAndTheListIsReadableInThePixels()
    {
        QFETCH(bool, dark);
        struct Restore {
            QPalette original = QGuiApplication::palette();
            ~Restore() { QGuiApplication::setPalette(original); }
        } restore;
        if (dark) {
            QPalette palette;
            palette.setColor(QPalette::Window, QColor("#202326"));
            palette.setColor(QPalette::WindowText, QColor("#FCFCFC"));
            palette.setColor(QPalette::Base, QColor("#141618"));
            palette.setColor(QPalette::AlternateBase, QColor("#1D1F22"));
            palette.setColor(QPalette::Text, QColor("#FCFCFC"));
            palette.setColor(QPalette::Button, QColor("#292C30"));
            palette.setColor(QPalette::ButtonText, QColor("#FCFCFC"));
            palette.setColor(QPalette::Highlight, QColor("#3DAEE9"));
            palette.setColor(QPalette::HighlightedText, QColor("#FCFCFC"));
            palette.setColor(QPalette::PlaceholderText, QColor("#A1A9B1"));
            QGuiApplication::setPalette(palette);
        }
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.loadCapabilities();
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.capabilities().value(QStringLiteral("loaded")).toBool() && controller.model()->count() == 3; }));
        // The VM form, with Windows and the Advanced section open so the most labels are showing.
        {
            QQuickWindow window;
            QQmlEngine engine;
            auto *form = create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateVmForm {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}});
            QVERIFY(form);
            host(window, form, QSizeF(420, 3000));
            all(form, QStringLiteral("guestBox")).first()->setProperty("currentIndex", 1);
            all(form, QStringLiteral("advancedCheck")).first()->setProperty("checked", true);
            QTest::qWait(150);
            int checked = 0;
            const QStringList failures = unreadable(window, form, &checked);
            QVERIFY2(failures.isEmpty(), qPrintable(failures.join(QLatin1Char('\n'))));
            QVERIFY2(checked >= 6, qPrintable(QString::number(checked)));
            delete form;
        }
        // The container form.
        {
            QQuickWindow window;
            QQmlEngine engine;
            auto *form = create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateContainerForm {}");
            QVERIFY(form);
            host(window, form, QSizeF(420, 900));
            int checked = 0;
            const QStringList failures = unreadable(window, form, &checked);
            QVERIFY2(failures.isEmpty(), qPrintable(failures.join(QLatin1Char('\n'))));
            QVERIFY2(checked >= 5, qPrintable(QString::number(checked)));
            delete form;
        }
        // The list with a VM's delete question open: its checkbox and its warnings.
        {
            QQuickWindow window;
            QQmlEngine engine;
            auto *view = create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}});
            QVERIFY(view);
            host(window, view, QSizeF(420, 1400));
            QVERIFY(QMetaObject::invokeMethod(all(view, QStringLiteral("moreButton")).at(2), "clicked"));
            QTest::qWait(60);
            QVERIFY(QMetaObject::invokeMethod(all(view, QStringLiteral("deleteVmButton")).first(), "clicked"));
            QTest::qWait(60);
            all(view, QStringLiteral("deleteDisksCheck")).first()->setProperty("checked", true);
            QTest::qWait(150);
            int checked = 0;
            const QStringList failures = unreadable(window, view, &checked);
            QVERIFY2(failures.isEmpty(), qPrintable(failures.join(QLatin1Char('\n'))));
            QVERIFY2(checked >= 10, qPrintable(QString::number(checked)));
            delete view;
        }
    }
};

QTEST_MAIN(TestRender)
#include "tst_render.moc"
