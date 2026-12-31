#include "RainbowEnvironmentPlan.h"

#include <QCoreApplication>
#include <QJsonDocument>
#include <QRegularExpression>
#include <algorithm>

namespace RainbowPlan {

static QString tr(const char *text) { return QCoreApplication::translate("RainbowEnvironmentPlan", text); }
static QString tr(const QString &text) { return QCoreApplication::translate("RainbowEnvironmentPlan", text.toUtf8().constData()); }

static const QStringList requirementKeys = {
    QStringLiteral("workload"), QStringLiteral("os"), QStringLiteral("display"), QStringLiteral("files"),
    QStringLiteral("network"), QStringLiteral("devices"), QStringLiteral("persistence")};

QJsonObject Candidate::toJson() const
{
    QJsonArray list;
    for (const ValidationResult &r : reasons) list.append(r.toJson());
    return {{QStringLiteral("provider"), provider}, {QStringLiteral("isolation"), isolation}, {QStringLiteral("fits"), fits}, {QStringLiteral("reasons"), list}};
}

QJsonObject Resolution::toJson() const
{
    return {{QStringLiteral("question"), question}, {QStringLiteral("key"), key}, {QStringLiteral("value"), value}, {QStringLiteral("label"), label}};
}

QJsonObject ConflictChoice::toJson() const
{
    QJsonArray why, other;
    for (const ValidationResult &r : reasons) why.append(r.toJson());
    for (const Resolution &r : alternatives) other.append(r.toJson());
    return {{QStringLiteral("key"), key}, {QStringLiteral("question"), question}, {QStringLiteral("reasons"), why}, {QStringLiteral("alternatives"), other}};
}

QJsonObject Plan::toJson() const
{
    QJsonObject reqs;
    for (const Requirement &r : requirements) {
        QJsonObject o{{QStringLiteral("value"), r.value}, {QStringLiteral("origin"), r.origin}, {QStringLiteral("question"), r.question}};
        if (!r.reason.isEmpty()) o.insert(QStringLiteral("reason"), r.reason);
        reqs.insert(r.key, o);
    }
    auto list = [](const QList<ValidationResult> &items) {
        QJsonArray a;
        for (const ValidationResult &r : items) a.append(r.toJson());
        return a;
    };
    QJsonArray candidateList;
    for (const Candidate &c : candidates) candidateList.append(c.toJson());
    QJsonObject presetObject;
    for (auto it = presets.begin(); it != presets.end(); ++it) presetObject.insert(it.key(), it.value().toJson());
    QJsonObject enforcedObject;
    for (auto it = enforced.begin(); it != enforced.end(); ++it) enforcedObject.insert(it.key(), it.value());
    QJsonObject o{
        {QStringLiteral("contractVersion"), contractVersion},
        {QStringLiteral("status"), status},
        {QStringLiteral("requirements"), reqs},
        {QStringLiteral("ask"), QJsonArray::fromStringList(ask)},
        {QStringLiteral("provider"), provider},
        {QStringLiteral("providerName"), providerName},
        {QStringLiteral("providerOrigin"), providerOrigin},
        {QStringLiteral("isolation"), isolation},
        {QStringLiteral("family"), family},
        {QStringLiteral("create"), create},
        {QStringLiteral("reason"), reason},
        {QStringLiteral("tie"), QJsonArray::fromStringList(tie)},
        {QStringLiteral("tieMatters"), tieMatters},
        {QStringLiteral("candidates"), candidateList},
        {QStringLiteral("presets"), presetObject},
        {QStringLiteral("preset"), preset},
        {QStringLiteral("resources"), resources.toJson()},
        {QStringLiteral("enforced"), enforcedObject},
        {QStringLiteral("warnings"), list(warnings)},
        {QStringLiteral("errors"), list(errors)},
    };
    if (conflict) {
        QJsonArray resolutions;
        for (const Resolution &r : conflict->resolutions) resolutions.append(r.toJson());
        QJsonArray choices;
        for (const ConflictChoice &c : conflict->choices) choices.append(c.toJson());
        o.insert(QStringLiteral("conflict"), QJsonObject{{QStringLiteral("problem"), conflict->problem.toJson()},
                                                         {QStringLiteral("blocking"), QJsonArray::fromStringList(conflict->blocking)},
                                                         {QStringLiteral("closest"), conflict->closest},
                                                         {QStringLiteral("resolutions"), resolutions},
                                                         {QStringLiteral("choices"), choices}});
    }
    return o;
}

struct Planner::Evaluation {
    bool available = false;
    bool fits = false; // meets every requirement, before the trust floor
    QList<ValidationResult> reasons;
    QStringList failingKeys;
    QList<ValidationResult> warnings;
};

Planner::Planner(const Contract &contract) : m_contract(contract) {}

QString Planner::needText(const QString &key, const QJsonValue &value) const
{
    const Question *q = m_contract.questionForKey(key);
    if (!q) return key;
    QStringList parts;
    const QJsonArray values = value.isArray() ? value.toArray() : QJsonArray{value};
    for (const QJsonValue &v : values) {
        const Choice *c = q->choice(v.toString());
        parts.append(c ? tr(c->need) : v.toString());
    }
    if (parts.size() <= 1) return parts.value(0);
    const QString last = parts.takeLast();
    return parts.join(QStringLiteral(", ")) + tr(" and ") + last;
}

bool Planner::validName(const QString &name) const
{
    const Field *f = m_contract.field(QStringLiteral("name"));
    const QRegularExpression pattern(f ? f->pattern : QStringLiteral("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$"));
    return pattern.match(name).hasMatch();
}

QMap<QString, Requirement> Planner::requirementsFor(const QJsonObject &answers, QList<ValidationResult> *errors) const
{
    QMap<QString, Requirement> reqs;
    for (auto it = answers.begin(); it != answers.end(); ++it) {
        const Question *q = m_contract.questionForKey(it.key());
        const QString shown = it.value().isArray() ? QString::fromUtf8(QJsonDocument(it.value().toArray()).toJson(QJsonDocument::Compact)) : it.value().toString();
        if (!q) {
            errors->append(m_contract.message(QStringLiteral("PLAN_UNKNOWN_ANSWER"), {shown, it.key()}, it.key()));
            continue;
        }
        QJsonValue value = it.value();
        bool ok = true;
        if (q->multi) {
            if (!value.isArray()) ok = false;
            QStringList ids;
            for (const QJsonValue &v : value.toArray()) {
                if (!v.isString() || !q->choice(v.toString()) || ids.contains(v.toString())) ok = false;
                else ids.append(v.toString());
            }
            // The order of the choices, so the same answers always give the same plan.
            std::sort(ids.begin(), ids.end(), [q](const QString &a, const QString &b) { return q->rank(a) < q->rank(b); });
            value = QJsonArray::fromStringList(ids);
        } else {
            ok = value.isString() && q->choice(value.toString());
        }
        if (!ok) {
            errors->append(m_contract.message(QStringLiteral("PLAN_UNKNOWN_ANSWER"), {shown, tr(q->text)}, q->id));
            continue;
        }
        reqs.insert(q->key, {q->key, value, QStringLiteral("answered"), QString(), q->id});
    }
    // What an answer implies, unless the person answered that question too.
    for (const Question &q : m_contract.questions()) {
        if (q.multi || !reqs.contains(q.key) || reqs.value(q.key).origin != QLatin1String("answered")) continue;
        const Choice *c = q.choice(reqs.value(q.key).value.toString());
        if (!c) continue;
        for (const Implication &imp : c->implies) {
            if (reqs.contains(imp.key)) continue;
            const Question *target = m_contract.questionForKey(imp.key);
            reqs.insert(imp.key, {imp.key, imp.value, QStringLiteral("inferred"), tr(imp.reason), target ? target->id : QString()});
        }
    }
    return reqs;
}

Planner::Evaluation Planner::evaluate(const ProviderDescriptor &p, const QMap<QString, Requirement> &reqs, const Capabilities &caps) const
{
    Evaluation e;
    const ProviderStatus status = caps.providers.value(p.id);
    e.available = status.status == QLatin1String("AVAILABLE");
    if (!e.available) {
        const QString why = !status.reason.isEmpty() ? status.reason
            : status.status.isEmpty() ? tr("the environment service did not report it.")
            : tr("its status is ") + status.status + QLatin1Char('.');
        e.reasons.append(m_contract.message(QStringLiteral("PLAN_PROVIDER_UNAVAILABLE"), {p.name, why}, QStringLiteral("provider")));
        return e;
    }
    const QStringList alwaysDevices = [&] {
        QStringList l;
        for (const QJsonValue &v : p.alwaysGrants.value(QStringLiteral("devices")).toArray()) l.append(v.toString());
        return l;
    }();
    // A provider can refuse an answer for a reason of its own (the contract's "refuses"): the reason is the message, the
    // answer is never changed or dropped, and the provider simply does not fit until the person changes it.
    const auto refusal = [&](const QString &key, const QString &value, const QString &field) {
        const QString code = p.refuses.value(key + QLatin1Char(':') + value);
        if (code.isEmpty()) return false;
        e.reasons.append(m_contract.message(code, {p.name}, field));
        e.failingKeys.append(key);
        return true;
    };
    for (const QString &key : requirementKeys) {
        if (!reqs.contains(key)) continue;
        const Question *q = m_contract.questionForKey(key);
        const QJsonValue value = reqs.value(key).value;
        const QStringList supported = p.supported(key);
        if (q && q->multi) {
            QStringList asked;
            for (const QJsonValue &v : value.toArray()) asked.append(v.toString());
            for (const QString &item : asked) {
                if (refusal(key, item, q->id)) continue;
                if (supported.contains(item) || alwaysDevices.contains(item)) continue;
                e.reasons.append(m_contract.message(QStringLiteral("PLAN_PROVIDER_CANNOT"), {p.name, needText(key, item)}, q->id));
                e.failingKeys.append(key);
            }
            QStringList extra;
            for (const QString &item : alwaysDevices) if (!asked.contains(item)) extra.append(item);
            if (!extra.isEmpty())
                e.warnings.append(m_contract.message(QStringLiteral("PLAN_GRANTS_MORE"), {p.name, needText(key, QJsonArray::fromStringList(extra))}, q->id));
        } else {
            const QString v = value.toString();
            const QString always = p.alwaysGrants.value(key).toString();
            if (refusal(key, v, q ? q->id : key)) {
                // Refused with its own reason, which is said instead of a generic "cannot".
            } else if (supported.contains(v)) {
                // Fine as asked.
            } else if (q && q->ordered && !always.isEmpty() && q->rank(always) >= q->rank(v)) {
                // It works, but only by granting more than was asked; never silently.
            } else {
                e.reasons.append(m_contract.message(QStringLiteral("PLAN_PROVIDER_CANNOT"), {p.name, needText(key, v)}, q ? q->id : key));
                e.failingKeys.append(key);
            }
            if (!always.isEmpty() && always != v && q && q->ordered && q->rank(always) > q->rank(v))
                e.warnings.append(m_contract.message(QStringLiteral("PLAN_GRANTS_MORE"), {p.name, needText(key, always)}, q->id));
        }
        const auto checkEvidence = [&](const QString &valueId) {
            const QStringList needed = p.needsEvidence.value(key + QLatin1Char(':') + valueId);
            QStringList missing;
            for (const QString &id : needed) if (!caps.evidence.contains(id)) missing.append(m_contract.evidenceLabel(id));
            if (missing.isEmpty()) return;
            e.reasons.append(m_contract.message(QStringLiteral("PLAN_MISSING_EVIDENCE"), {p.name, missing.join(tr(" and ")), needText(key, valueId)}, q ? q->id : key));
            e.failingKeys.append(key);
        };
        if (value.isArray()) for (const QJsonValue &v : value.toArray()) checkEvidence(v.toString());
        else checkEvidence(value.toString());
    }
    if (p.id == QLatin1String("libvirt-system") && reqs.contains(QStringLiteral("devices"))) {
        bool sound = false, microphone = false;
        for (const QJsonValue &v : reqs.value(QStringLiteral("devices")).value.toArray()) {
            if (v.toString() == QLatin1String("sound")) sound = true;
            if (v.toString() == QLatin1String("microphone")) microphone = true;
        }
        const QString display = reqs.value(QStringLiteral("display")).value.toString();
        // Both ride the SPICE viewer, so both need a SPICE display. Each is refused or warned on its own, never merged.
        if (sound) {
            if (display == QLatin1String("none")) {
                e.reasons.append(m_contract.message(QStringLiteral("PLAN_SYSTEM_SOUND_REFUSED"), {p.name}, QStringLiteral("devices")));
                e.failingKeys.append(QStringLiteral("devices"));
            } else
                e.warnings.append(m_contract.message(QStringLiteral("PLAN_SYSTEM_SPICE_SOUND"), {p.name}, QStringLiteral("devices")));
        }
        if (microphone) {
            if (display == QLatin1String("none")) {
                e.reasons.append(m_contract.message(QStringLiteral("PLAN_SYSTEM_MICROPHONE_REFUSED"), {p.name}, QStringLiteral("devices")));
                e.failingKeys.append(QStringLiteral("devices"));
            } else
                e.warnings.append(m_contract.message(QStringLiteral("PLAN_SYSTEM_SPICE_MICROPHONE"), {p.name}, QStringLiteral("devices")));
        }
    }
    if (reqs.contains(QStringLiteral("devices"))) {
        QStringList asked;
        for (const QJsonValue &v : reqs.value(QStringLiteral("devices")).value.toArray()) asked.append(v.toString());
        const QString display = reqs.contains(QStringLiteral("display")) ? reqs.value(QStringLiteral("display")).value.toString() : QString();
        const QString os = reqs.contains(QStringLiteral("os")) ? reqs.value(QStringLiteral("os")).value.toString() : QString();
        if (p.family == QLatin1String("vm")) {
            // The graphics card reaches a VM as virtio GPU with OpenGL through the SPICE display, and only a guest with a
            // driver for it can use it. Each limit is said, and the answer is kept, never dropped.
            if (asked.contains(QStringLiteral("gpu")) && p.devices.contains(QStringLiteral("gpu"))) {
                if (display == QLatin1String("none")) {
                    e.reasons.append(m_contract.message(QStringLiteral("PLAN_VM_GPU_NEEDS_DISPLAY"), {p.name}, QStringLiteral("devices")));
                    e.failingKeys.append(QStringLiteral("devices"));
                }
                if (os == QLatin1String("windows")) {
                    e.reasons.append(m_contract.message(QStringLiteral("PLAN_VM_GPU_WINDOWS"), {p.name}, QStringLiteral("devices")));
                    e.failingKeys.append(QStringLiteral("devices"));
                }
            }
            // A microphone is part of the guest's sound device, so asking for it alone also gives the guest playback.
            if (asked.contains(QStringLiteral("microphone")) && !asked.contains(QStringLiteral("sound")) && p.devices.contains(QStringLiteral("microphone")))
                e.warnings.append(m_contract.message(QStringLiteral("PLAN_VM_MICROPHONE_WITH_SOUND"), {p.name}, QStringLiteral("devices")));
            // A VM has no route for a video node, only for a USB device, so a camera is handed over as the whole device.
            if (asked.contains(QStringLiteral("camera")) && p.devices.contains(QStringLiteral("camera")))
                e.warnings.append(m_contract.message(QStringLiteral("PLAN_VM_CAMERA_WHOLE_USB"), {p.name}, QStringLiteral("devices")));
        } else if (p.id == QLatin1String("podman-user") && (asked.contains(QStringLiteral("sound")) || asked.contains(QStringLiteral("microphone")))) {
            // The container is given the PipeWire socket; PipeWire does not split playback from recording on it.
            e.warnings.append(m_contract.message(QStringLiteral("PLAN_PIPEWIRE_SOUND_AND_MICROPHONE"), {p.name}, QStringLiteral("devices")));
        }
    }
    if (p.id == QLatin1String("libvirt-system") && reqs.contains(QStringLiteral("files")) &&
        reqs.value(QStringLiteral("files")).value.toString() != QLatin1String("none"))
        e.warnings.append(m_contract.message(QStringLiteral("PLAN_SYSTEM_SHARE_SQUASHED"), {p.name}, QStringLiteral("files")));
    for (auto it = p.warnWithout.begin(); it != p.warnWithout.end(); ++it)
        if (!caps.evidence.contains(it.key())) e.warnings.append(m_contract.message(it.value(), {p.name}, QStringLiteral("provider")));
    e.failingKeys.removeDuplicates();
    e.fits = e.reasons.isEmpty();
    return e;
}

static qint64 roundDown(qint64 value, qint64 step) { return step > 0 ? value - value % step : value; }

Plan Planner::plan(const Request &request, const Capabilities &caps) const
{
    Plan plan;
    plan.contractVersion = m_contract.version();
    QList<ValidationResult> errors;
    plan.requirements = requirementsFor(request.answers, &errors);
    for (const Question &q : m_contract.questions())
        if (!plan.requirements.contains(q.key)) plan.ask.append(q.id);

    const QString trust = plan.requirements.value(QStringLiteral("trust")).value.toString();
    const QString floorId = m_contract.trustFloor(trust);
    const int floor = floorId.isEmpty() ? 0 : m_contract.isolationStrength(floorId);
    const QString trustNeed = needText(QStringLiteral("trust"), trust);

    const QString family = request.family;
    if (!family.isEmpty() && family != QLatin1String("container") && family != QLatin1String("vm"))
        errors.append(m_contract.message(QStringLiteral("PLAN_UNKNOWN_ANSWER"), {family, tr("environment kind")}, QStringLiteral("family")));
    const auto inFamily = [&](const ProviderDescriptor &p) { return family.isEmpty() || p.family == family; };
    QList<Evaluation> evaluations;
    for (const ProviderDescriptor &p : m_contract.providers()) {
        Evaluation e = evaluate(p, plan.requirements, caps);
        if (!inFamily(p)) {
            e.available = false;
            e.fits = false;
            e.reasons = {m_contract.message(QStringLiteral("PLAN_PROVIDER_CANNOT"), {p.name, tr("run as the selected environment kind")}, QStringLiteral("family"))};
        }
        Candidate c{p.id, p.isolation, e.fits, e.reasons};
        if (e.fits && m_contract.isolationStrength(p.isolation) < floor) {
            c.fits = false;
            c.reasons.append(m_contract.message(QStringLiteral("PLAN_BELOW_TRUST_FLOOR"),
                                                {p.name, m_contract.isolationLabel(p.isolation), trustNeed, m_contract.isolationLabel(floorId)}, QStringLiteral("q.trust")));
        }
        plan.candidates.append(c);
        evaluations.append(e);
    }

    const ProviderDescriptor *chosen = nullptr;
    int chosenIndex = -1;
    if (!request.provider.isEmpty()) {
        chosen = m_contract.provider(request.provider);
        if (!chosen) {
            errors.append(m_contract.message(QStringLiteral("PLAN_PROVIDER_UNKNOWN"), {request.provider}, QStringLiteral("provider")));
        } else {
            for (int i = 0; i < m_contract.providers().size(); ++i) if (m_contract.providers().at(i).id == chosen->id) chosenIndex = i;
            errors.append(plan.candidates.at(chosenIndex).reasons);
            plan.providerOrigin = QStringLiteral("answered");
            plan.reason = tr("Chosen by hand.");
        }
    } else {
        QList<int> best;
        int bestStrength = -1;
        for (int i = 0; i < plan.candidates.size(); ++i) {
            if (!plan.candidates.at(i).fits) continue;
            const int s = m_contract.isolationStrength(plan.candidates.at(i).isolation);
            if (s > bestStrength) { bestStrength = s; best.clear(); }
            if (s == bestStrength) best.append(i);
        }
        std::stable_sort(best.begin(), best.end(), [this](int a, int b) {
            return m_contract.providers().at(a).name.compare(m_contract.providers().at(b).name, Qt::CaseInsensitive) < 0;
        });
        if (!best.isEmpty()) {
            chosenIndex = best.first();
            chosen = &m_contract.providers().at(chosenIndex);
            plan.providerOrigin = QStringLiteral("planned");
            if (best.size() > 1) {
                for (int i : best) plan.tie.append(m_contract.providers().at(i).id);
                const ProviderDescriptor &a = m_contract.providers().at(best.at(0));
                const ProviderDescriptor &b = m_contract.providers().at(best.at(1));
                plan.warnings.append(m_contract.message(QStringLiteral("PLAN_TIE"), {a.name, b.name, a.name}, QStringLiteral("provider")));
                for (int i : best.mid(1)) {
                    const ProviderDescriptor &o = m_contract.providers().at(i);
                    if (o.create != a.create || o.alwaysGrants != a.alwaysGrants || o.limits != a.limits) plan.tieMatters = true;
                }
            }
            // Why this one: either nothing is stronger, or the strongest that was passed over says why.
            int strongest = 0;
            for (const ProviderDescriptor &p : m_contract.providers())
                if (inFamily(p)) strongest = qMax(strongest, m_contract.isolationStrength(p.isolation));
            const QString label = m_contract.isolationLabel(chosen->isolation);
            if (bestStrength >= strongest) {
                plan.reason = tr("%1 (%2): the strongest isolation there is.").arg(label, chosen->name);
            } else {
                QString passed;
                for (int s = strongest; s > bestStrength && passed.isEmpty(); --s) {
                    for (int i = 0; i < plan.candidates.size() && passed.isEmpty(); ++i) {
                        if (m_contract.isolationStrength(plan.candidates.at(i).isolation) == s && evaluations.at(i).available && !plan.candidates.at(i).reasons.isEmpty())
                            passed = plan.candidates.at(i).reasons.first().text;
                    }
                    for (int i = 0; i < plan.candidates.size() && passed.isEmpty(); ++i) {
                        if (m_contract.isolationStrength(plan.candidates.at(i).isolation) == s && !plan.candidates.at(i).reasons.isEmpty())
                            passed = plan.candidates.at(i).reasons.first().text;
                    }
                }
                plan.reason = tr("%1 (%2): the strongest isolation that works here. %3").arg(label, chosen->name, passed).trimmed();
            }
        } else {
            Conflict conflict;
            int closestIndex = -1;
            QList<int> functional, available;
            for (int i = 0; i < evaluations.size(); ++i) {
                if (evaluations.at(i).available) available.append(i);
                if (evaluations.at(i).fits) functional.append(i);
            }
            if (!functional.isEmpty()) {
                int strongestBelow = 0;
                for (int i : functional) strongestBelow = qMax(strongestBelow, m_contract.isolationStrength(plan.candidates.at(i).isolation));
                QString belowId;
                for (const ProviderDescriptor &p : m_contract.providers()) if (m_contract.isolationStrength(p.isolation) == strongestBelow) belowId = p.isolation;
                conflict.problem = m_contract.message(QStringLiteral("PLAN_TRUST_CONFLICT"),
                                                      {m_contract.isolationLabel(belowId), trustNeed, m_contract.isolationLabel(floorId)}, QStringLiteral("q.trust"));
                for (int i : available)
                    if (m_contract.isolationStrength(plan.candidates.at(i).isolation) >= floor) conflict.blocking.append(evaluations.at(i).failingKeys);
                conflict.blocking.append(QStringLiteral("trust"));
            } else if (available.isEmpty()) {
                conflict.problem = m_contract.message(QStringLiteral("PLAN_NO_PROVIDER"), {tr("create environments")}, QStringLiteral("provider"));
            } else {
                // The closest is judged among providers that can do what the request is for; a provider that cannot even run that
                // workload or system is not "nearly there" however few other answers it fails.
                const QString workloadId = plan.requirements.value(QStringLiteral("workload")).value.toString();
                const QString osId = plan.requirements.value(QStringLiteral("os")).value.toString();
                QList<int> pool;
                for (int i : available) {
                    const ProviderDescriptor &p = m_contract.providers().at(i);
                    if ((workloadId.isEmpty() || p.workloads.contains(workloadId)) && (osId.isEmpty() || p.os.contains(osId))) pool.append(i);
                }
                if (pool.isEmpty()) pool = available;
                int closest = pool.first();
                for (int i : pool) if (evaluations.at(i).reasons.size() < evaluations.at(closest).reasons.size()) closest = i;
                closestIndex = closest;
                conflict.closest = m_contract.providers().at(closest).id;
                conflict.blocking = evaluations.at(closest).failingKeys;
                QStringList needs;
                for (const QString &key : conflict.blocking) needs.append(needText(key, plan.requirements.value(key).value));
                const QString last = needs.size() > 1 ? needs.takeLast() : QString();
                conflict.problem = m_contract.message(QStringLiteral("PLAN_NO_PROVIDER"),
                                                      {last.isEmpty() ? needs.value(0) : needs.join(QStringLiteral(", ")) + tr(" and ") + last}, QStringLiteral("provider"));
            }
            conflict.blocking.removeDuplicates();
            // Which single answer would let something at or above the floor work; trust is offered last.
            auto works = [&](const QMap<QString, Requirement> &reqs) {
                const QString t = reqs.value(QStringLiteral("trust")).value.toString();
                const QString f = m_contract.trustFloor(t);
                const int fs = f.isEmpty() ? 0 : m_contract.isolationStrength(f);
                for (const ProviderDescriptor &p : m_contract.providers())
                    if (inFamily(p) && m_contract.isolationStrength(p.isolation) >= fs && evaluate(p, reqs, caps).fits) return true;
                return false;
            };
            QList<const Question *> order;
            for (const Question &q : m_contract.questions()) if (q.key != QLatin1String("trust")) order.append(&q);
            if (const Question *t = m_contract.questionForKey(QStringLiteral("trust"))) order.append(t);
            for (const Question *q : order) {
                // What it is and which system it runs are the point of the request, not something to trade away.
                if (q->key == QLatin1String("workload") || q->key == QLatin1String("os") || !plan.requirements.contains(q->key)) continue;
                const QJsonValue current = plan.requirements.value(q->key).value;
                QList<QPair<QJsonValue, QString>> alternatives;
                if (q->multi) {
                    for (const QJsonValue &v : current.toArray()) {
                        QJsonArray without;
                        for (const QJsonValue &w : current.toArray()) if (w != v) without.append(w);
                        const Choice *c = q->choice(v.toString());
                        alternatives.append({without, tr("Without: ") + (c ? tr(c->label) : v.toString())});
                    }
                } else {
                    for (const Choice &c : q->choices) if (c.id != current.toString()) alternatives.append({c.id, tr(c.label)});
                }
                for (const auto &alt : alternatives) {
                    QMap<QString, Requirement> changed = plan.requirements;
                    changed[q->key].value = alt.first;
                    changed[q->key].origin = QStringLiteral("answered");
                    if (works(changed)) conflict.resolutions.append({q->id, q->key, alt.first, alt.second});
                }
            }
            // Every answer the closest provider cannot meet, each with what that provider can do for it, judged alone: several blockers
            // at once still each get their own way out, and nothing is changed until the person picks one.
            if (closestIndex >= 0) {
                const ProviderDescriptor &cand = m_contract.providers().at(closestIndex);
                for (const QString &key : conflict.blocking) {
                    const Question *q = m_contract.questionForKey(key);
                    if (!q || key == QLatin1String("trust") || !plan.requirements.contains(key)) continue;
                    ConflictChoice choice;
                    choice.key = key;
                    choice.question = q->id;
                    for (const ValidationResult &r : evaluations.at(closestIndex).reasons)
                        if (r.field == q->id) choice.reasons.append(r);
                    const QJsonValue current = plan.requirements.value(key).value;
                    const auto fitsAlone = [&](const QJsonValue &value) {
                        QMap<QString, Requirement> changed = plan.requirements;
                        changed[key].value = value;
                        changed[key].origin = QStringLiteral("answered");
                        return !evaluate(cand, changed, caps).failingKeys.contains(key);
                    };
                    // What it is and which system it runs are the point of the request, not something to trade away.
                    if (key == QLatin1String("workload") || key == QLatin1String("os")) {
                        // Reasons only.
                    } else if (q->multi) {
                        for (const QJsonValue &v : current.toArray()) {
                            QJsonArray without;
                            for (const QJsonValue &w : current.toArray()) if (w != v) without.append(w);
                            const Choice *c = q->choice(v.toString());
                            // Only an item this provider cannot do is worth dropping.
                            if (cand.supported(key).contains(v.toString()) || cand.alwaysGrants.value(key).toArray().contains(v)) continue;
                            choice.alternatives.append({q->id, key, without, tr("Without: ") + (c ? tr(c->label) : v.toString())});
                        }
                    } else {
                        for (const Choice &c : q->choices)
                            if (c.id != current.toString() && fitsAlone(c.id)) choice.alternatives.append({q->id, key, c.id, tr(c.label)});
                    }
                    conflict.choices.append(choice);
                }
            }
            plan.conflict = conflict;
        }
    }

    if (chosen) {
        plan.provider = chosen->id;
        plan.providerName = chosen->name;
        plan.isolation = chosen->isolation;
        plan.create = chosen->create;
        plan.family = chosen->family;
        if (chosenIndex >= 0) plan.warnings.append(evaluations.at(chosenIndex).warnings);
        plan.enforced.insert(QStringLiteral("cpu"), chosen->limits.value(QStringLiteral("cpu")));
        plan.enforced.insert(QStringLiteral("memory"), chosen->limits.value(QStringLiteral("memory")));
        plan.enforced.insert(QStringLiteral("disk"), chosen->limits.value(QStringLiteral("disk")));

        // Resources: the OS's needs, the host after its own reserve, and the provider's limits.
        const QString os = plan.requirements.contains(QStringLiteral("os")) ? plan.requirements.value(QStringLiteral("os")).value.toString() : QStringLiteral("linux");
        std::optional<OsRequirement> need = m_contract.osRequirement(chosen->family, os);
        if (!need) need = m_contract.osRequirement(chosen->family, QStringLiteral("linux"));
        if (!need) need = m_contract.osRequirement(QStringLiteral("vm"), QStringLiteral("other"));
        const Resources minimum = need ? need->minimum : Resources{1, 256, 1};
        const Resources recommended = need ? need->recommended : minimum;
        const QJsonObject reserve = m_contract.hostReserve();
        const HostResources &host = caps.host;
        const bool known = host.known();
        const int cpuAvail = known ? qMax(1, host.threads - reserve.value(QStringLiteral("threads")).toInt()) : recommended.cpu * 2;
        const qint64 memReserve = known ? qMax<qint64>(host.memoryMiB * reserve.value(QStringLiteral("memoryPercent")).toInt() / 100,
                                                      reserve.value(QStringLiteral("memoryMinMiB")).toInteger()) : 0;
        const qint64 memAvail = known ? qMax<qint64>(0, host.memoryMiB - memReserve) : recommended.memoryMiB * 2;
        const qint64 diskAvail = host.diskFreeGiB > 0 ? qMax<qint64>(0, host.diskFreeGiB - reserve.value(QStringLiteral("diskGiB")).toInteger()) : recommended.diskGiB * 2;
        const QString osLabel = [&] {
            const Question *q = m_contract.questionForKey(QStringLiteral("os"));
            const Choice *c = q ? q->choice(os) : nullptr;
            return c ? tr(c->label) : os;
        }();
        if (minimum.memoryMiB > memAvail)
            errors.append(m_contract.message(QStringLiteral("PLAN_HOST_TOO_SMALL"), {tr("%1 MiB of memory").arg(minimum.memoryMiB), osLabel}, QStringLiteral("resources.memoryMiB")));
        if (chosen->limits.value(QStringLiteral("disk")) && minimum.diskGiB > diskAvail)
            errors.append(m_contract.message(QStringLiteral("PLAN_HOST_TOO_SMALL"), {tr("%1 GiB of storage").arg(minimum.diskGiB), osLabel}, QStringLiteral("resources.diskGiB")));
        if (minimum.cpu > cpuAvail)
            plan.warnings.append(m_contract.message(QStringLiteral("PLAN_OVERSUBSCRIBED"), {tr("%1 processor threads").arg(minimum.cpu), tr("%1 threads").arg(cpuAvail)}, QStringLiteral("resources.cpu")));

        const auto clampTo = [](qint64 value, qint64 low, qint64 high) { return qMax(low, qMin(value, qMax(low, high))); };
        Resources light = minimum;
        Resources medium{int(clampTo(recommended.cpu, minimum.cpu, cpuAvail)),
                         clampTo(recommended.memoryMiB, minimum.memoryMiB, roundDown(memAvail / 2, 256)),
                         clampTo(recommended.diskGiB, minimum.diskGiB, diskAvail)};
        Resources heavy{int(qMax<qint64>(medium.cpu, cpuAvail * 3 / 4)),
                        qMax(medium.memoryMiB, roundDown(memAvail * 3 / 4, 256)),
                        qMax(medium.diskGiB, qMin(recommended.diskGiB * 2, diskAvail))};
        plan.presets.insert(QStringLiteral("light"), light);
        plan.presets.insert(QStringLiteral("medium"), medium);
        plan.presets.insert(QStringLiteral("heavy"), heavy);

        if (request.resources) {
            const Resources r = *request.resources;
            plan.resources = r;
            const auto range = [&](const QString &field, const QString &label, qint64 value, qint64 low, qint64 high, qint64 spare, const QString &unit) {
                if (value < low || value > high) {
                    errors.append(m_contract.message(QStringLiteral("PLAN_FIELD_RANGE"), {label, QString::number(low) + unit, QString::number(high) + unit}, field));
                } else if (value > spare) {
                    plan.warnings.append(m_contract.message(QStringLiteral("PLAN_OVERSUBSCRIBED"), {QString::number(value) + unit, QString::number(spare) + unit}, field));
                }
            };
            range(QStringLiteral("resources.cpu"), tr("Processor threads"), r.cpu, minimum.cpu, known ? host.threads : cpuAvail, cpuAvail, QString());
            range(QStringLiteral("resources.memoryMiB"), tr("Memory"), r.memoryMiB, minimum.memoryMiB, known ? host.memoryMiB : memAvail, memAvail, QStringLiteral(" MiB"));
            range(QStringLiteral("resources.diskGiB"), tr("Storage"), r.diskGiB, minimum.diskGiB, host.diskFreeGiB > 0 ? host.diskFreeGiB : diskAvail, diskAvail, QStringLiteral(" GiB"));
            const QList<QPair<QString, QString>> dims{{QStringLiteral("cpu"), tr("processor")}, {QStringLiteral("memory"), tr("memory")}, {QStringLiteral("disk"), tr("storage")}};
            for (const auto &dim : dims)
                if (!plan.enforced.value(dim.first))
                    plan.warnings.append(m_contract.message(QStringLiteral("PLAN_LIMIT_NOT_ENFORCED"), {chosen->name, dim.second}, QStringLiteral("resources.") + dim.first));
        } else {
            const QString preset = request.preset.isEmpty() ? m_contract.defaultPreset() : request.preset;
            if (!plan.presets.contains(preset)) {
                errors.append(m_contract.message(QStringLiteral("PLAN_UNKNOWN_ANSWER"), {preset, tr("Size")}, QStringLiteral("resources.preset")));
            } else {
                plan.preset = preset;
                plan.resources = plan.presets.value(preset);
            }
        }
    }

    if (!request.name.isEmpty() && !validName(request.name))
        errors.append(m_contract.message(QStringLiteral("PLAN_NAME_INVALID"), {}, QStringLiteral("name")));

    plan.errors = errors;
    if (!errors.isEmpty()) plan.status = QStringLiteral("invalid");
    else if (plan.conflict) plan.status = QStringLiteral("conflict");
    else if (!plan.ask.isEmpty()) plan.status = QStringLiteral("needs-answers");
    else plan.status = QStringLiteral("ready");
    return plan;
}

QStringList Planner::visibleQuestions(const Plan &plan, UiMode mode) const
{
    QStringList ids;
    if (mode == UiMode::Simple) {
        ids = plan.ask;
        if (plan.tieMatters) ids.append(QStringLiteral("provider"));
        return ids;
    }
    for (const Question &q : m_contract.questions()) ids.append(q.id);
    if (mode == UiMode::Advanced || !plan.tie.isEmpty()) ids.append(QStringLiteral("provider"));
    return ids;
}

QList<PanelState> Planner::panels(const QString &providerId, UiMode mode) const
{
    QList<PanelState> list;
    const ProviderDescriptor *p = m_contract.provider(providerId);
    const QString modeName = uiModeName(mode);
    for (const Panel &panel : m_contract.panels()) {
        if (!panel.modes.contains(modeName)) continue;
        PanelState state{panel, true, {}};
        for (const QString &need : panel.needs) {
            bool met = false;
            for (const QString &alternative : need.split(QLatin1Char('|'))) if (p && p->panels.contains(alternative)) met = true;
            if (!met) state.missing.append(need);
        }
        state.available = state.missing.isEmpty();
        list.append(state);
    }
    return list;
}

QJsonObject Planner::createRequest(const Plan &plan, const CreateInput &input, QString *error) const
{
    QString ignored;
    if (!error) error = &ignored;
    error->clear();
    if (!plan.ready()) {
        *error = tr("The plan is not ready: %1.").arg(plan.status);
        return {};
    }
    if (!validName(input.name)) {
        *error = m_contract.message(QStringLiteral("PLAN_NAME_INVALID"), {}).text;
        return {};
    }
    const auto req = [&](const char *key) { return plan.requirements.value(QLatin1String(key)).value; };
    QStringList devices;
    for (const QJsonValue &v : req("devices").toArray()) devices.append(v.toString());
    const QString os = req("os").toString();
    QString image = input.image;
    if (image.isEmpty() && plan.family == QLatin1String("container")) {
        for (const ImageEntry &entry : m_contract.images())
            if (entry.isDefault && entry.family == plan.family && entry.os == (os.isEmpty() ? QStringLiteral("linux") : os)) image = entry.ref;
    }
    if (plan.create == QLatin1String("distrobox-create")) {
        return {{QStringLiteral("op"), plan.create}, {QStringLiteral("name"), input.name}, {QStringLiteral("image"), image}};
    }
    const QString files = req("files").toString();
    const QString network = req("network").toString();
    if (files.startsWith("chosen-") && input.folders.isEmpty()) {
        *error = tr("Choose at least one folder to share.");
        return {};
    }
    // A camera or USB device is attached only when it was asked for and one listed device was chosen for it. A chosen device
    // that was not asked for, an ask with no choice, or a path that is not a listed node builds no request: nothing is attached
    // by guessing, and nothing chosen is dropped.
    const auto nodeProblem = [&](const char *device, const QString &label, const QString &node, const QString &shape) -> QString {
        const bool asked = devices.contains(QLatin1String(device));
        if (!asked && !node.isEmpty()) return tr("A %1 was chosen but was not asked for, so nothing is attached. Clear the choice or ask for it.").arg(label);
        if (asked && node.isEmpty()) return tr("Choose which %1 to use.").arg(label);
        if (!node.isEmpty() && !QRegularExpression(shape).match(node).hasMatch()) return tr("%1 is not a %2 this computer lists.").arg(node, label);
        return {};
    };
    const QString videoShape = QStringLiteral("^/dev/video[0-9]+$");
    const QString usbShape = QStringLiteral("^/dev/bus/usb/[0-9]{3}/[0-9]{3}$");
    if (plan.create == QLatin1String("integrated-create")) {
        for (const QString &problem : {nodeProblem("camera", tr("camera"), input.videoNode, videoShape), nodeProblem("usb", tr("USB device"), input.usbNode, usbShape)}) {
            if (problem.isEmpty()) continue;
            *error = problem;
            return {};
        }
        QJsonArray nodes;
        if (!input.videoNode.isEmpty()) nodes.append(input.videoNode);
        if (!input.usbNode.isEmpty()) nodes.append(input.usbNode);
        QJsonArray folders;
        if (files.startsWith(QLatin1String("chosen-"))) {
            for (const CreateInput::Folder &f : input.folders)
                folders.append(QJsonObject{{QStringLiteral("hostPath"), f.path}, {QStringLiteral("containerPath"), f.path},
                                           {QStringLiteral("readOnly"), files == QLatin1String("chosen-read") || f.readOnly}});
        }
        QJsonObject limits;
        if (plan.enforced.value(QStringLiteral("cpu"))) limits.insert(QStringLiteral("cpus"), double(plan.resources.cpu));
        if (plan.enforced.value(QStringLiteral("memory"))) limits.insert(QStringLiteral("memoryMiB"), plan.resources.memoryMiB);
        QJsonObject spec{
            {QStringLiteral("name"), input.name},
            {QStringLiteral("image"), image},
            // PipeWire has one socket for playing and recording, so a microphone asks for the same connection as sound.
            {QStringLiteral("audio"), devices.contains(QStringLiteral("sound")) || devices.contains(QStringLiteral("microphone"))},
            {QStringLiteral("display"), req("display").toString() == QLatin1String("app-window")},
            {QStringLiteral("folders"), folders},
            {QStringLiteral("gpu"), devices.contains(QStringLiteral("gpu")) ? QStringLiteral("DRI") : QStringLiteral("NONE")},
            {QStringLiteral("home"), files == QLatin1String("home") ? QStringLiteral("READ_WRITE") : files == QLatin1String("home-read") ? QStringLiteral("READ_ONLY") : QStringLiteral("NONE")},
            {QStringLiteral("limits"), limits},
            {QStringLiteral("network"), network == QLatin1String("none") ? QStringLiteral("NONE") : network == QLatin1String("host") ? QStringLiteral("HOST") : QStringLiteral("DEFAULT")},
            {QStringLiteral("pull"), QStringLiteral("MISSING")},
        };
        if (!nodes.isEmpty()) spec.insert(QStringLiteral("devices"), nodes);
        if (input.acceptUnverifiedImage) spec.insert("acceptUnverifiedImage", true);
        return {{QStringLiteral("op"), plan.create}, {QStringLiteral("name"), input.name}, {QStringLiteral("spec"), spec}};
    }
    if (plan.create == QLatin1String("vm")) {
        // The provider decides the libvirt connection, and the request says so: a system request that did not name its
        // connection would be defined in the user's session instead, which is a different trust level.
        const bool system = plan.provider == QLatin1String("libvirt-system");
        // A plan that is ready never reaches here with what the system connection refuses: the plan itself says so, before
        // Create, and keeps the answers. This is the last guard for a plan edited by hand, with the same reason, so a request
        // the service would reject is never built and nothing is dropped to make it pass.
        if (system) {
            const ProviderDescriptor *descriptor = m_contract.provider(plan.provider);
            if (devices.contains(QStringLiteral("sound")) && req("display").toString() != QLatin1String("full-desktop")) {
                *error = m_contract.message(QStringLiteral("PLAN_SYSTEM_SOUND_REFUSED"), {descriptor ? descriptor->name : plan.provider}).text;
                return {};
            }
            if (devices.contains(QStringLiteral("microphone")) && req("display").toString() != QLatin1String("full-desktop")) {
                *error = m_contract.message(QStringLiteral("PLAN_SYSTEM_MICROPHONE_REFUSED"), {descriptor ? descriptor->name : plan.provider}).text;
                return {};
            }
            for (const QString &asked : QStringList{QStringLiteral("files:") + files}) {
                const bool isFiles = asked.startsWith(QLatin1String("files:"));
                if (!isFiles && !devices.contains(QStringLiteral("sound"))) continue;
                const QString code = descriptor ? descriptor->refuses.value(asked) : QString();
                if (code.isEmpty()) continue;
                *error = m_contract.message(code, {descriptor->name}).text;
                return {};
            }
        }
        // A VM carries what its provider offers: sound, and where libvirt and the host support them, a microphone, the
        // graphics card (virtio GPU through SPICE), a chosen USB device, and a chosen USB camera (as its whole USB device). A plan
        // edited by hand to ask for anything else builds no request, so a selection is never silently dropped.
        const ProviderDescriptor *vmProvider = m_contract.provider(plan.provider);
        for (const QString &device : devices) {
            if (vmProvider && vmProvider->devices.contains(device)) continue;
            *error = m_contract.message(QStringLiteral("PLAN_PROVIDER_CANNOT"), {vmProvider ? vmProvider->name : plan.provider, needText(QStringLiteral("devices"), device)}).text;
            return {};
        }
        const bool wantsGpu = devices.contains(QStringLiteral("gpu"));
        const bool wantsMicrophone = devices.contains(QStringLiteral("microphone"));
        if (wantsGpu && req("display").toString() != QLatin1String("full-desktop")) {
            *error = m_contract.message(QStringLiteral("PLAN_VM_GPU_NEEDS_DISPLAY"), {vmProvider ? vmProvider->name : plan.provider}).text;
            return {};
        }
        if (wantsGpu && os == QLatin1String("windows")) {
            *error = m_contract.message(QStringLiteral("PLAN_VM_GPU_WINDOWS"), {vmProvider ? vmProvider->name : plan.provider}).text;
            return {};
        }
        // A camera reaches a VM only as the USB device the probe mapped its video node to. The mapping comes from the probe
        // report (videoUsbNode), never from a second choice; without one, or without the node, nothing is built.
        for (const QString &problem : {nodeProblem("camera", tr("camera"), input.videoNode, videoShape), nodeProblem("usb", tr("USB device"), input.usbNode, usbShape)}) {
            if (problem.isEmpty()) continue;
            *error = problem;
            return {};
        }
        if (!input.videoNode.isEmpty()) {
            if (!QRegularExpression(usbShape).match(input.videoUsbNode).hasMatch()) {
                *error = tr("%1 is not a USB camera this computer can hand to a virtual machine, so nothing is attached.").arg(input.videoNode);
                return {};
            }
            if (input.videoUsbNode == input.usbNode) {
                *error = tr("The camera and the USB device chosen are the same device. Choose the camera or the USB device, not both.");
                return {};
            }
        }
        if (wantsMicrophone && input.hostArch != QLatin1String("X86_64")) {
            *error = tr("The microphone is offered to x86-64 virtual machines only, so nothing is attached.");
            return {};
        }
        if ((!input.usbNode.isEmpty() || !input.videoNode.isEmpty()) && input.hostArch == QLatin1String("S390X")) {
            *error = tr("An IBM Z virtual machine has no USB bus, so the USB device or camera cannot be attached.");
            return {};
        }
        if ((devices.contains(QStringLiteral("sound")) || wantsMicrophone) && !system) {
            if (input.runtimeDir.isEmpty()) {
                *error = tr("Sound was asked for, but this desktop's sound runtime folder (XDG_RUNTIME_DIR) is not known, so the VM cannot be connected to it. Turn sound off or start the desktop session normally.");
                return {};
            }
        }
        const bool windows = os == QLatin1String("windows");
        bool emulated = false;
        for (const ValidationResult &w : plan.warnings) if (w.code == QLatin1String("PLAN_SLOW_EMULATION")) emulated = true;
        const QString bus = input.hostArch == QLatin1String("X86_64") ? QStringLiteral("SATA") : QStringLiteral("USB");
        QJsonArray disks{QJsonObject{{QStringLiteral("path"), input.diskPath}, {QStringLiteral("format"), QStringLiteral("QCOW2")},
                                     {QStringLiteral("bus"), windows ? QStringLiteral("SATA") : QStringLiteral("VIRTIO")},
                                     {QStringLiteral("createSizeGiB"), plan.resources.diskGiB}}};
        if (!input.installer.isEmpty())
            disks.append(QJsonObject{{QStringLiteral("path"), input.installer}, {QStringLiteral("cdrom"), true}, {QStringLiteral("readOnly"), true}, {QStringLiteral("bus"), bus}});
        QJsonObject spec{
            {QStringLiteral("name"), input.name},
            {QStringLiteral("guest"), windows ? QStringLiteral("WINDOWS_11") : QStringLiteral("LINUX")},
            {QStringLiteral("arch"), input.hostArch},
            {QStringLiteral("cpus"), plan.resources.cpu},
            {QStringLiteral("memoryMiB"), plan.resources.memoryMiB},
            {QStringLiteral("acceleration"), emulated ? QStringLiteral("TCG") : QStringLiteral("KVM")},
            {QStringLiteral("firmware"), QStringLiteral("UEFI")},
            {QStringLiteral("tpm"), windows},
            {QStringLiteral("video"), windows ? QStringLiteral("QXL") : wantsGpu ? QStringLiteral("VIRTIO_3D") : QStringLiteral("VIRTIO")},
            {QStringLiteral("display"), req("display").toString() == QLatin1String("full-desktop") ? QStringLiteral("SPICE") : QStringLiteral("NONE")},
            {QStringLiteral("network"), network == QLatin1String("none") ? QStringLiteral("NONE") : network == QLatin1String("host") ? QStringLiteral("BRIDGE") : QStringLiteral("USER")},
            {QStringLiteral("disks"), disks},
        };
        if (os == "android") spec.insert("guest", "ANDROID");
        if (os == "other") spec.insert("guest", "OTHER");
        if (req("persistence").toString() == "discard") spec.insert("discardDiskChanges", true);
        if (input.initializeShares || input.installGuestAgent) {
            if (os != "linux" || (input.initializeShares && files == "none")) {
                *error = tr("First-boot setup needs Linux and any folders you asked to mount.");
                return {};
            }
            spec.insert("provisioning", QJsonObject{
                {"type", "dev.droidtop.shared.containers.engine.VmProvisioning.CloudInit"},
                {"seedIsoPath", input.diskPath + ".cidata.iso"},
                {"mountHome", input.initializeShares && files.startsWith("home")},
                {"mountFolders", input.initializeShares && files.startsWith("chosen-")},
                {"installGuestAgent", input.installGuestAgent}});
        }
        if (system) spec.insert(QStringLiteral("connection"), QStringLiteral("SYSTEM"));
        if (network == QLatin1String("host")) spec.insert(QStringLiteral("bridge"), input.bridge);
        // The whole home folder is only an access level here: the service resolves the real directory of the user it runs as, so
        // no path of this computer is ever written into the request.
        if (files == QLatin1String("home") || files == QLatin1String("home-read"))
            spec.insert(QStringLiteral("home"), files == QLatin1String("home") ? QStringLiteral("READ_WRITE") : QStringLiteral("READ_ONLY"));
        if (files.startsWith(QLatin1String("chosen-"))) {
            QJsonArray shares;
            int i = 0;
            for (const CreateInput::Folder &f : input.folders)
                shares.append(QJsonObject{{QStringLiteral("hostDir"), f.path}, {QStringLiteral("tag"), QStringLiteral("host%1").arg(++i)},
                                          {QStringLiteral("readOnly"), files == QLatin1String("chosen-read") || f.readOnly}});
            if (!shares.isEmpty()) spec.insert(QStringLiteral("shares"), shares);
        }
        if (devices.contains(QStringLiteral("sound")) || wantsMicrophone) {
            if (system) spec.insert(QStringLiteral("spiceAudio"), true);
            else spec.insert(QStringLiteral("pipewireRuntimeDir"), input.runtimeDir);
        }
        if (wantsMicrophone) spec.insert(QStringLiteral("microphone"), true);
        if (!input.usbNode.isEmpty()) spec.insert(QStringLiteral("usbDevices"), QJsonArray{input.usbNode});
        if (!input.videoNode.isEmpty())
            spec.insert(QStringLiteral("cameras"), QJsonArray{QJsonObject{{QStringLiteral("videoNode"), input.videoNode}, {QStringLiteral("usbNode"), input.videoUsbNode}}});
        return {{QStringLiteral("op"), plan.create}, {QStringLiteral("name"), input.name}, {QStringLiteral("spec"), spec}};
    }
    *error = tr("No create operation is known for %1.").arg(plan.create);
    return {};
}

} // namespace RainbowPlan
