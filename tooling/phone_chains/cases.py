"""同一份 Python 代码交给本机和 Gateway 的 execute_code，断言使用独立夹具预期。"""

_SCENARIOS = {
    'CH01': '''
image = phone.media.list(types=['image'])[0]
vector = phone.embed(image)
assert vector.dimensions == 768 and vector.space_id
hits = phone.vectors.search(vector, limit=2)
assert hits[0].ref == image.ref and hits[0].score > .99
''',
    'CH02': '''
video = phone.media.list(types=['video'])[0]
frame = video.frame(position_ms=1000)
assert frame.timestamp_ms == 1000 and frame.kind == 'image'
assert '猫' in phone.vision.describe(frame).description
''',
    'CH03': '''
video = phone.media.list(types=['video'])[0]
audio = video.audio(start_ms=0, end_ms=1000)
assert audio.kind == 'audio' and audio.start_ms == 0 and audio.end_ms == 1000
v = phone.embedding.audio(audio)
assert abs(v.similarity(v) - 1) < 1e-5
''',
    'CH04': '''
hit = phone.search('猫', sources=['image'])[0]
assert hit.ref == 'image:1'
assert phone.media.get(hit).ref == hit.ref
assert hit.thumbnail().kind == 'image'
''',
    'CH05': '''
first = phone.search('猫', sources=['image'])[0]
hits = phone.search(first, sources=['image'], exclude_ids=[first.ref], limit=1)
assert len(hits) == 1 and hits[0].ref == 'image:2'
''',
    'CH06': '''
event = phone.calendar.events(start_date='2026-12-19', end_date='2026-12-20')[0]
guests = event.attendees()
matches = {p.email: phone.contacts.find_by_email(email=p.email) for p in guests if p.email}
assert matches['a@example.org'][0].display_name == '张三'
assert len(matches['shared@example.org']) == 2
''',
    'CH07': '''
person = phone.contacts.find_by_email(email='a@example.org')[0]
assert len(person.phones) == 1
reply = phone.intent(kind='dial', number=person.phones[0].number)
assert reply['number'] == '13800000001'
''',
    'CH08': '''
notice = phone.notifications.list()[0]
assert '猫' in notice.text
vector = phone.embedding.text(notice.text)
assert phone.search(vector, sources=['image'])[0].ref == 'image:1'
''',
    'CH09': '''
image = phone.media.list(types=['image'])[1]
assert phone.vision.describe(image).description
assert not phone.search('测试别名', sources=['annotation'])
revision = phone.annotation.update(image, expected_revision=0, changes={'tags':['测试别名']}).revision
assert phone.search('测试别名', sources=['annotation'])[0].ref == image.ref
try:
    phone.annotation.update(image, expected_revision=0, changes={'tags':['过期']})
except PhoneError:
    pass
else:
    raise AssertionError('旧版本写入成功')
phone.annotation.reset(image, expected_revision=revision)
assert not phone.search('测试别名', sources=['annotation'])
''',
    'CH10': '''
hit = phone.search('猫', sources=['image'])[0]
assert phone.resources.validate(hit).valid
try:
    phone.media.get('image:deleted')
except PhoneError as exc:
    assert exc.code == 'NOT_FOUND'
else:
    raise AssertionError('失效引用仍可读')
''',
    'CH11': '''
refs = [item.ref for item in phone.media.iter(types=['image'], limit=2)]
assert refs == ['image:'+str(i) for i in range(1,6)], refs
''',
    'CH12': '''
branches = []
for email in ['a@example.org','shared@example.org']:
    people = phone.contacts.find_by_email(email=email)
    if len(people) == 1:
        branches.append(phone.contacts.get(people[0]).display_name)
    else:
        branches.append(len(phone.notifications.list(limit=1)))
assert branches == ['张三', 1]
''',
    'CH13': '''
out = []
for ref in ['image:deleted', 'image:1']:
    try:
        out.append(phone.media.get(ref).ref)
    except PhoneError as error:
        out.append(error.code)
assert out == ['NOT_FOUND','image:1']
''',
    'CH14': '''
assert 'media' in phone.tools()
photo = phone.media.list(types=['image'], limit=1)[0]
assert photo.ref == 'image:1' and photo.kind == 'image'
assert phone.media.get(photo).ref == photo.ref
''',
    'CH15': '''
image = phone.media.list(types=['image'])[0]
batch = phone.resources.resolve_batch([image, 'image:deleted', image])
assert [r.ok for r in batch.items] == [True, False, True]
assert batch.items[0].resource.ref == batch.items[2].resource.ref == image.ref
assert phone.media.get(batch.items[2].resource).ref == image.ref
''',
}

CASES = {name: 'from hermes_phone import phone, PhoneError\n' + body + f'\nprint("PASS {name}")\n'
         for name, body in _SCENARIOS.items()}
