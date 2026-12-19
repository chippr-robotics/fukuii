package com.chipprbots.ethereum.network.p2p

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.network.rlpx.Frame
import com.chipprbots.ethereum.network.rlpx.FrameCodec
import com.chipprbots.ethereum.network.rlpx.Header
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPSerializable
import com.chipprbots.ethereum.rlp.rawDecode
import com.chipprbots.ethereum.testing.Tags.*

class FrameCodecSpec extends AnyFlatSpec with Matchers:

  import DummyMsg.*

  it should "send message and receive a response" taggedAs (UnitTest, NetworkTest) in new SecureChannelSetup:
    val frameCodec = new FrameCodec(secrets)
    val remoteFrameCodec = new FrameCodec(remoteSecrets)

    val sampleMessage: DummyMsg = DummyMsg(2310, ByteString("Sample Message"))
    val sampleMessageEncoded: ByteString = sampleMessage.toBytes
    val sampleMessageFrame: Frame = Frame(
      Header(sampleMessageEncoded.length, 0, None, Some(sampleMessageEncoded.length)),
      sampleMessage.code,
      sampleMessageEncoded
    )
    val sampleMessageData: ByteString = remoteFrameCodec.writeFrames(Seq(sampleMessageFrame))
    val sampleMessageReadFrames: Seq[Frame] = frameCodec.readFrames(sampleMessageData)
    val sampleMessageReadMessage: DummyMsg = sampleMessageReadFrames.head.payload.toArray[Byte].toSample

    sampleMessageReadMessage shouldBe sampleMessage

  /** One frame of [[DummyMsg]] written by the remote side, and the codec that reads it. */
  trait OneFrame extends SecureChannelSetup:
    val frameCodec: FrameCodec = new FrameCodec(secrets)
    val remoteFrameCodec: FrameCodec = new FrameCodec(remoteSecrets)
    val encoded: ByteString = DummyMsg(7, ByteString("payload")).toBytes
    val written: ByteString =
      remoteFrameCodec.writeFrames(Seq(Frame(Header(encoded.length, 0, None, None), DummyMsg.code, encoded)))

    def flipped(at: Int): ByteString =
      val bytes = written.toArray
      bytes(at) = (bytes(at) ^ 0x01).toByte
      ByteString(bytes)

  it should "refuse a frame whose header MAC does not match, as a FrameError (B-1005)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OneFrame:
    val thrown: FrameCodec.FrameError = intercept[FrameCodec.FrameError](frameCodec.readFrames(flipped(20)))
    thrown.getMessage shouldBe "MAC mismatch"

  it should "refuse a frame whose body MAC does not match, as a FrameError (B-1005)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OneFrame:
    val thrown: FrameCodec.FrameError =
      intercept[FrameCodec.FrameError](frameCodec.readFrames(flipped(written.length - 1)))
    thrown.getMessage shouldBe "MAC mismatch"

  it should "read the frame when nothing was changed" taggedAs (UnitTest, NetworkTest) in new OneFrame:
    frameCodec.readFrames(written).map(_.payload) shouldBe Seq(encoded)

  it should "turn malformed RLP in a frame into a FrameError, and pass a value through" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val thrown: FrameCodec.FrameError =
      intercept[FrameCodec.FrameError](FrameCodec.decodeOrFail("frame header")(rlp.decode[Seq[Int]](Array[Byte](0x05))))
    thrown.getMessage should startWith("malformed frame header: ")
    thrown.getCause shouldBe a[rlp.RLPException]
    FrameCodec.decodeOrFail("frame header")(rlp.decode[Seq[Int]](rlp.encode(Seq(1, 2)))) shouldBe Seq(1, 2)
  }

  object DummyMsg:
    val code: Int = 2323

    implicit class DummyMsgEnc(val underlyingMsg: DummyMsg) extends MessageSerializable with RLPSerializable:
      override def code: Int = DummyMsg.code

      override def toRLPEncodable: RLPEncodeable =
        import com.chipprbots.ethereum.rlp.RLPImplicits.{intEncDec, byteStringEncDec}
        RLPList(
          intEncDec.encode(underlyingMsg.aField),
          byteStringEncDec.encode(underlyingMsg.anotherField)
        )
      override def toShortString: String = underlyingMsg.toShortString

    implicit class DummyMsgDec(val bytes: Array[Byte]):
      def toSample: DummyMsg =
        import com.chipprbots.ethereum.rlp.RLPImplicits.{intEncDec, byteArrayEncDec}
        rawDecode(bytes) match
          case RLPList(aField, anotherField) =>
            DummyMsg(aField.decodeAs[Int]("aField"), ByteString(anotherField.decodeAs[Array[Byte]]("anotherField")))
          case _ => throw new RuntimeException("Cannot decode Status")

  case class DummyMsg(aField: Int, anotherField: ByteString) extends Message:
    override def code: Int = DummyMsg.code
    override def toShortString: String = toString
